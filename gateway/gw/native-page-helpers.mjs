// ─────────────────────────────────────────────────────────────────────
//  native-page-helpers.mjs —— 原生会话分页游标、跨页 tool_result 回填、尾统计与活快照 LRU
// ─────────────────────────────────────────────────────────────────────
import { readSessionForward } from "./transcript.mjs";
import { cachedModels, effectiveCompactLines, withWindows } from "./models.mjs";
import { PROVIDER, providerById } from "./providers.mjs";
import { effectiveModel } from "./sessmodel.mjs";
import { readAgentIndex } from "./agents.mjs";
import { poolPort } from "./engine-port.mjs";
import { tasksOf } from "./tasks.mjs";

export const SESSION_SNAP_MAX = 128;
export const SESSION_SNAP_MAX_BYTES = 16 << 20;

const sessionSnapLru = new Map();
let sessionSnapBytes = 0;

export function parseCompoundCursor(raw) {
  if (raw == null || raw === "") return null;
  const s = String(raw).trim();
  const parts = s.split(":");
  const byteOffset = Number(parts[0]);
  const blockIndex = parts.length > 1 ? Number(parts[1]) : 0;
  if (!Number.isFinite(byteOffset) || byteOffset < 0) return null;
  return {
    byteOffset: Math.floor(byteOffset),
    blockIndex: Number.isFinite(blockIndex) && blockIndex >= 0 ? Math.floor(blockIndex) : 0,
  };
}

export function collectToolResults(items, out = {}) {
  for (const it of items || []) {
    if (it && it.role === "tool_result" && it.id) {
      out[it.id] = {
        ok: it.ok !== false,
        text: String(it.text || ""),
        cancelled: !!it.cancelled,
        ...(it.isBgLaunch ? { isBgLaunch: true } : {}),
      };
    }
  }
  return out;
}

export function foldAgentStates(agents) {
  const byKey = new Map();
  const folded = [];
  for (const ag of Array.isArray(agents) ? agents : []) {
    if (!ag || typeof ag !== "object") continue;
    const k = typeof ag.k === "string" ? ag.k.toLowerCase() : "";
    if (k === "msg" || k === "msg_ok") continue;
    const id = ag.id != null && String(ag.id) !== "" ? String(ag.id) : "";
    const toolId = (ag.toolId != null && String(ag.toolId) !== "")
      ? String(ag.toolId)
      : (ag.tool != null && String(ag.tool) !== "" ? String(ag.tool) : "");
    const convId = (ag.conversationId != null && String(ag.conversationId) !== "")
      ? String(ag.conversationId)
      : (ag.convId != null && String(ag.convId) !== "" ? String(ag.convId) : "");
    const primary = id || toolId || convId;
    if (!primary) continue;
    let rec = byKey.get(primary) || (toolId ? byKey.get(toolId) : null) || (convId ? byKey.get(convId) : null);
    if (!rec) {
      rec = { id, toolId, conversationId: convId, status: "" };
      folded.push(rec);
    } else {
      if (id && !rec.id) rec.id = id;
      if (toolId && !rec.toolId) rec.toolId = toolId;
      if (convId && !rec.conversationId) rec.conversationId = convId;
    }
    if (rec.id) byKey.set(rec.id, rec);
    if (rec.toolId) byKey.set(rec.toolId, rec);
    if (rec.conversationId) byKey.set(rec.conversationId, rec);

    if (k === "spawn" || k === "resume") {
      rec.status = ag.status ? String(ag.status) : "running";
    } else if (k === "done") {
      rec.status = ag.status ? String(ag.status) : "done";
    } else if (ag.status !== undefined && ag.status !== null && String(ag.status) !== "") {
      rec.status = String(ag.status);
    } else if (!rec.status) {
      rec.status = "running";
    }
  }
  return folded;
}

export function loadSessionLedgers(sid, cwd = "") {
  let agents = [];
  let bgList = [];
  try {
    const rawAg = (sid && cwd) ? readAgentIndex(cwd, sid) : null;
    if (Array.isArray(rawAg)) agents = foldAgentStates(rawAg);
    else if (rawAg && typeof rawAg === "object") agents = foldAgentStates(Array.isArray(rawAg.agents) ? rawAg.agents : Object.values(rawAg));
  } catch { /* 读取子代理索引失败时回退空账本 */ }
  try {
    const rawBg = sid ? poolPort().getPoolBg(sid) : null;
    if (Array.isArray(rawBg)) bgList = rawBg;
    else if (rawBg && typeof rawBg === "object") bgList = Object.values(rawBg);
  } catch { /* 读取后台任务池失败时回退空账本 */ }
  return { agents, bgList };
}

export function hasPendingTools(blocks) {
  for (const b of blocks) {
    if (b && b.type === "tool_group" && Array.isArray(b.items)) {
      if (b.items.some((it) => it && it.kind === "tool" && (it.status === "running" || it.status === "background" || it.status === "unknown"))) return true;
    }
  }
  return false;
}

function mapLedgerStatus(raw, fallback = "") {
  const s = String(raw || fallback).toLowerCase();
  if (s === "running" || s === "pending" || s === "in_progress") return "background";
  if (s === "failed" || s === "error" || s === "timeout" || s === "timed_out") return "error";
  if (s === "stopped" || s === "cancelled" || s === "canceled" || s === "aborted") return "cancelled";
  return "done";
}

export function applyExtraToolResultsInPlace(blocks, extraRes, mod = null, opts = {}) {
  if (!Array.isArray(blocks) || !extraRes) return;
  const o = opts || {};
  const agents = foldAgentStates(o.agents);
  const bgList = Array.isArray(o.bgList) ? o.bgList : [];
  for (const b of blocks) {
    if (!b || b.type !== "tool_group" || !Array.isArray(b.items)) continue;
    let changed = false;
    for (const item of b.items) {
      if (!item || item.kind !== "tool" || !item.id) continue;
      const res = extraRes[item.id];
      if (!res) continue;
      if (item.status === "running" || item.status === "background" || item.status === "unknown" || item.outputPreview === "") {
        const resOk = res.ok !== false;
        const resCancelled = !!res.cancelled;
        const resText = String(res.text || "");
        let nextStatus = resCancelled ? "cancelled" : resOk ? "done" : "error";
        if (!resCancelled && resOk) {
          let parsedInput = null;
          try {
            if (typeof item.inputPreview === "string" && item.inputPreview.trim().startsWith("{")) {
              parsedInput = JSON.parse(item.inputPreview);
            }
          } catch { /* 非 JSON 输入预览按普通字符串处理 */ }
          const hasDirectAgentRec = agents.some((ag) => ag.toolId === item.id || ag.id === item.id);
          const isBgLaunch = Boolean(res.isBgLaunch)
            || hasDirectAgentRec
            || (mod && typeof mod.isAsyncAgentResult === "function" && mod.isAsyncAgentResult(item.name, parsedInput, resText, resOk))
            || (mod && typeof mod.isBgShellResult === "function" && mod.isBgShellResult(item.name, parsedInput, resText, resOk));
          if (isBgLaunch) {
            let ledgerStatus = null;
            for (const ag of agents) {
              if ((ag.toolId && ag.toolId === item.id) || (ag.id && ag.id === item.id)) {
                ledgerStatus = mapLedgerStatus(ag.status);
              }
            }
            if (!ledgerStatus) {
              for (const ag of agents) {
                if ((ag.id && resText.includes(String(ag.id))) || (ag.conversationId && resText.includes(String(ag.conversationId)))) {
                  ledgerStatus = mapLedgerStatus(ag.status);
                }
              }
            }
            if (!ledgerStatus) {
              const cmd = parsedInput && typeof parsedInput === "object" ? String(parsedInput.CommandLine || parsedInput.command || "") : "";
              for (const bg of bgList) {
                if (!bg || typeof bg !== "object") continue;
                const matched = (bg.toolId && bg.toolId === item.id)
                  || (bg.id && resText.includes(String(bg.id)))
                  || (cmd && bg.cmd && String(bg.cmd) === cmd);
                if (matched) ledgerStatus = mapLedgerStatus(bg.status, "running");
              }
            }
            nextStatus = ledgerStatus || "background";
          }
        }
        item.status = nextStatus;
        item.outputPreview = resText.slice(0, 1600);
        changed = true;
      }
    }
    if (changed) {
      if (mod && typeof mod.summarizeGroupTitle === "function") {
        const meta = mod.summarizeGroupTitle(b.items);
        b.title = meta.title;
        b.summary = meta.summary;
        b.status = meta.status;
      } else {
        let running = 0, bg = 0, errs = 0, interr = 0, unk = 0, cancel = 0, ok = 0;
        for (const item of b.items) {
          if (!item) continue;
          if (item.status === "running") running++;
          else if (item.status === "background") bg++;
          else if (item.kind !== "thinking") {
            if (item.status === "error") errs++;
            else if (item.status === "interrupted") interr++;
            else if (item.status === "unknown") unk++;
            else if (item.status === "cancelled") cancel++;
            else ok++;
          } else if (item.status === "error") errs++;
        }
        b.status = running > 0 ? "running"
          : bg > 0 ? "background"
          : errs > 0 ? "error"
          : interr > 0 ? "interrupted"
          : unk > 0 ? "unknown"
          : (cancel > 0 && ok === 0) ? "cancelled"
          : "done";
      }
    }
  }
}

export function parseNonNegInt(raw) {
  const n = (typeof raw === "number" || (typeof raw === "string" && raw.trim() !== "")) ? Number(raw) : NaN;
  return (Number.isFinite(n) && n >= 0) ? n : null;
}

export function extractLiveContextState(log) {
  if (!Array.isArray(log) || !log.length) return undefined;
  for (let i = log.length - 1; i >= 0; i--) {
    const e = log[i];
    if (!e || typeof e !== "object") continue;
    const isCmpDone = e.type === "compacted" || e.type === "context_compacted"
      || (e.type === "compact" && (e.status === "completed" || e.status === "done"));
    if (isCmpDone) {
      const p = parseNonNegInt(e.post ?? e.postTokens);
      return p !== null ? { tokens: p, estimated: Boolean(e.estimated || e.approx), unknown: false } : { tokens: null, estimated: false, unknown: true };
    }
    if (e.type === "usage") {
      const n = parseNonNegInt(e.contextTokens ?? e.used ?? e.context_tokens);
      if (n !== null) return { tokens: n, estimated: Boolean(e.estimated || e.approx || e.context_estimated), unknown: false };
    }
  }
  return undefined;
}

export function sessionContextMeta(sid, liveLog = null) {
  let liveWin = 0;
  if (Array.isArray(liveLog)) {
    for (let i = liveLog.length - 1; i >= 0; i--) {
      const e = liveLog[i];
      if (e && e.type === "usage" && Number(e.contextWindow) > 0) {
        liveWin = Number(e.contextWindow);
        break;
      }
    }
  }
  try {
    const now = effectiveModel(sid || "");
    const pp = providerById(now.provider) || PROVIDER;
    const own = withWindows(cachedModels(pp), pp);
    const want = now.model || pp.defaultModel;
    const cur = (want ? own.find((m) => m.id === want) : own[0]) || {};
    const cw = (pp.protocol === "openai" || pp.protocol === "codex-relay")
      ? (Number(cur.context_window) || 0)
      : (liveWin > 0 ? liveWin : (Number(cur.context_window) || 0));
    const lines = effectiveCompactLines(cw, pp);
    return { contextWindow: cw, compactLine: Number(lines.compactLine) || 0 };
  } catch { /* 读取上下文窗口配置失败时回退实时值 */ return { contextWindow: liveWin, compactLine: 0 }; }
}

export function buildSessionTailFields(sid, snapLog, ctxState, durationMs, outputTokens) {
  const ctxMeta = sessionContextMeta(sid, snapLog);
  const tok = ctxState && typeof ctxState === "object" ? ctxState.tokens : ctxState;
  const hasCtx = typeof tok === "number" && Number.isFinite(tok) && tok >= 0;
  const est = hasCtx && Boolean(ctxState?.estimated);
  const unk = !hasCtx && Boolean(ctxState?.unknown);
  return {
    ...(hasCtx ? { contextTokens: tok, ...(est ? { contextEstimated: true } : {}) } : (unk ? { contextCleared: true, contextUnknown: true } : {})),
    contextWindow: ctxMeta.contextWindow,
    compactLine: ctxMeta.compactLine,
    lastRunDurationMs: durationMs,
    lastRunOutputTokens: outputTokens,
    tasks: tasksOf(sid),
  };
}

export async function backfillPendingTools(file, afterOff, excludeFrom, blocks, mod, live, ledgers) {
  const lookahead = await readSessionForward(file, { after: afterOff, limit: 16, excludeFrom });
  const extraRes = collectToolResults(lookahead.items);
  if (Object.keys(extraRes).length) {
    applyExtraToolResultsInPlace(blocks, extraRes, mod, { live: !!live, agents: ledgers.agents, bgList: ledgers.bgList });
  }
}

export function snapshotLiveLog(log) {
  if (!Array.isArray(log) || !log.length) return [];
  const n = log.length;
  const last = log[n - 1];
  return [...log.slice(0, n - 1), last && typeof last === "object" ? { ...last } : last];
}

/** 边深拷贝边计费，超限立刻中止返回 null，避免先整份深拷贝再因超预算丢弃（B5-04） */
export function cloneLogEntriesBounded(log, maxBytes = SESSION_SNAP_MAX_BYTES) {
  if (!Array.isArray(log) || !log.length) return { logSnap: [], bytes: 64 };
  const out = [];
  let bytes = 64 + log.length * 48;
  if (bytes > maxBytes) return null;
  for (let i = 0; i < log.length; i++) {
    const e = log[i];
    if (!e || typeof e !== "object") {
      bytes += 16;
      if (bytes > maxBytes) return null;
      out.push(e);
      continue;
    }
    let json = "";
    try { json = JSON.stringify(e); } catch { return null; }
    bytes += json.length * 2;
    if (bytes > maxBytes) return null;
    out.push(JSON.parse(json));
  }
  return { logSnap: out, bytes };
}

export function putSessionSnap(liveRunId, busBoot, busSeq, logSnap, sessionId, preBytes) {
  if (!liveRunId || !Array.isArray(logSnap)) return;
  const bytes = typeof preBytes === "number" ? preBytes : (64 + logSnap.length * 64);
  if (bytes > SESSION_SNAP_MAX_BYTES) return;
  const key = `${liveRunId}:${busBoot}.${busSeq}`;
  const existing = sessionSnapLru.get(key);
  if (existing) {
    sessionSnapBytes = Math.max(0, sessionSnapBytes - (existing.bytes || 0));
    sessionSnapLru.delete(key);
  }
  while ((sessionSnapLru.size >= SESSION_SNAP_MAX || sessionSnapBytes + bytes > SESSION_SNAP_MAX_BYTES) && sessionSnapLru.size > 0) {
    const oldestKey = sessionSnapLru.keys().next().value;
    const old = sessionSnapLru.get(oldestKey);
    sessionSnapLru.delete(oldestKey);
    sessionSnapBytes = Math.max(0, sessionSnapBytes - (old?.bytes || 0));
  }
  sessionSnapLru.set(key, { liveRunId, busBoot, busSeq, logSnap, sessionId: sessionId || "", bytes });
  sessionSnapBytes += bytes;
}

export function takeSessionSnap(skipRunId, lastId) {
  if (!skipRunId || !lastId) return null;
  const key = `${skipRunId}:${lastId}`;
  const hit = sessionSnapLru.get(key);
  if (!hit) return null;
  sessionSnapLru.delete(key);
  sessionSnapLru.set(key, hit);
  return hit;
}

export function clearSessionSnaps() {
  sessionSnapLru.clear();
  sessionSnapBytes = 0;
}

export function approxPayloadBytes(v, depth = 0, state = { nodes: 0 }) {
  if (v == null) return 8;
  if (typeof v === "string") return v.length * 2;
  if (typeof v !== "object") return 16;
  if (depth > 3 || state.nodes >= 64) return 64;
  state.nodes++;
  let n = 32;
  if (Array.isArray(v)) {
    for (let i = 0; i < v.length && state.nodes < 64; i++) n += approxPayloadBytes(v[i], depth + 1, state);
    return n;
  }
  for (const k of Object.keys(v)) {
    if (state.nodes >= 64) break;
    n += k.length * 2 + approxPayloadBytes(v[k], depth + 1, state);
  }
  return n;
}

export function approxEventBytes(ev) {
  if (!ev || typeof ev !== "object") return 128;
  let bytes = 128;
  for (const k of ["text", "output", "delta", "summary", "error", "detail", "message", "diff", "preview", "patch"]) {
    if (typeof ev[k] === "string") bytes += ev[k].length * 2;
  }
  if (ev.input && typeof ev.input === "object") bytes += approxPayloadBytes(ev.input);
  return bytes;
}

export function projectPlanTasksEvent(ev, sid) {
  const raw = Array.isArray(ev.plan) ? ev.plan : (Array.isArray(ev.steps) ? ev.steps : null);
  if (!raw) return null;
  const tasks = [];
  for (let i = 0; i < raw.length; i++) {
    const s = raw[i];
    if (!s || typeof s !== "object") continue;
    const st = String(s.status || "").toLowerCase();
    const norm = (st === "completed" || st === "done") ? "completed" : ((st === "in_progress" || st === "inprogress") ? "in_progress" : "pending");
    tasks.push({ id: String(s.id || (i + 1)), subject: String(s.step || s.title || s.subject || s.content || ""), status: norm });
  }
  return { type: "tasks", sessionId: sid || "", tasks };
}
