// ─────────────────────────────────────────────────────────────────────
//  codex-events.mjs —— Codex ThreadItem 19 变体事件翻译、#66955 补全与 144Hz 背压（L1）
// ─────────────────────────────────────────────────────────────────────
import { CFG, log } from "./config.mjs";
import { redactCommandDelta, redactLiveOutput } from "./codex-guard.mjs";
import { formatCommandArgv } from "./codex-guard-rules.mjs";
import { handleImageGenerationItem } from "./codex-imagegen.mjs";
import { noteCodexRateLimits } from "./codex-usage.mjs";
import { applyCompactedOutcomeToState, createCompactUsageTracker, extractLastContextTokens, syncCompactedPostUpdateToState, syncCompactTrackerContext } from "./codex-compact-usage.mjs";
import { createThinkTagSplitter } from "./codex-proxy-think.mjs";
import { classifyCodex413Error } from "./codex-proxy-budget.mjs";
import { CMD_HEAD_BYTES, CMD_MEM_CAP_BYTES, CMD_TAIL_BYTES, DIFF_TIER1_BYTES, DIFF_TIER1_LINES, DIFF_TIER2_BYTES, DIFF_TIER2_LINES, applyOutputBackpressure, createFrameBatcher, degradeDiffPayload, safeStr } from "./codex-events-backpressure.mjs";

export { CMD_HEAD_BYTES, CMD_MEM_CAP_BYTES, CMD_TAIL_BYTES, DIFF_TIER1_BYTES, DIFF_TIER1_LINES, DIFF_TIER2_BYTES, DIFF_TIER2_LINES, applyOutputBackpressure, createFrameBatcher, degradeDiffPayload };

export const THREAD_ITEM_TYPES = Object.freeze([
  "userMessage", "hookPrompt", "agentMessage", "functionCallOutput", "plan",
  "reasoning", "commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall",
  "collabAgentToolCall", "subAgentActivity", "webSearch", "imageView", "sleep",
  "imageGeneration", "enteredReviewMode", "exitedReviewMode", "contextCompaction",
]);

export function isOptedOutLegacyNotification(method) {
  const m = String(method || "");
  return m.startsWith("codex/event/") || m.startsWith("rawResponseItem/");
}

const AUTH_ERR_RE = /\b(?:401|unauthorized|refresh_token_invalidated|token_expired|token[_ -]?refresh[_ -]?failed|invalid_grant|auth[_ -]?expired|authentication[_ -]?error|re-?authenticate)\b/i;
const ZERO_USAGE = Object.freeze({ inputTokens: 0, cachedInputTokens: 0, cacheWriteInputTokens: 0, outputTokens: 0, reasoningOutputTokens: 0 });
const USAGE_KEYS = ["inputTokens", "cachedInputTokens", "cacheWriteInputTokens", "outputTokens", "reasoningOutputTokens"];

/** 识别 Codex OAuth 401 / refresh_token 失效 / 令牌过期错误（#39696） */
export function isCodexAuthError(payload) {
  if (!payload) return false;
  const errObj = payload?.error && typeof payload.error === "object" ? payload.error : payload;
  const info = errObj?.codexErrorInfo ?? payload?.codexErrorInfo ?? null;
  if (info && typeof info === "object") {
    if (Number(info.httpStatusCode ?? info.statusCode ?? info.status) === 401) return true;
    if (AUTH_ERR_RE.test(safeStr(info.type ?? info.code ?? info.kind ?? info.error ?? info.reason ?? info))) return true;
  } else if (typeof info === "string" && AUTH_ERR_RE.test(info)) return true;
  if (Number(errObj?.httpStatusCode ?? errObj?.statusCode ?? errObj?.status ?? payload?.status) === 401) return true;
  return AUTH_ERR_RE.test(safeStr(errObj?.message ?? payload?.message ?? (typeof payload === "string" ? payload : "")));
}

function normUsageSnap(src) {
  if (!src || typeof src !== "object" || !USAGE_KEYS.some((k) => src[k] !== undefined)) return null;
  return Object.fromEntries(USAGE_KEYS.map((k) => [k, Math.max(0, Number(src[k]) || 0)]));
}

const subUsage = (a, b) => Object.fromEntries(USAGE_KEYS.map((k) => [k, Math.max(0, a[k] - b[k])]));

/** 创建单 Turn/Thread 事件翻译状态 */
export function createCodexEventState({
  threadId = "", logDir = "", diffDir = "", workspace = CFG.workspace, onLegacyLeak = null, prevTotalUsage = null,
  suppressReportedContextWindow = false, knownContextWindow = 0, proxyPort = 0, providerId = "",
} = {}) {
  const initTotal = normUsageSnap(prevTotalUsage);
  return {
    threadId: String(threadId || ""), turnId: "", text: "", thinking: "", planText: "",
    segments: [], tools: new Map(), itemTextStreamed: new Map(), itemReasoningStreamed: new Map(),
    itemPlanStreamed: new Map(), itemPlanSeg: new Map(), itemThinkSplits: new Map(), activeReasoningItems: new Set(), emittedImageIds: new Set(),
    pendingFileChanges: new Map(), // itemId -> { changes, startedAtMs, status } (#66955)
    pendingFileChangeWaiters: new Map(), // itemId -> Array<() => void>
    approvalStats: null,
    subagents: new Map(), usage: null,
    turnBaseTotalUsage: initTotal ? { ...initTotal } : null, lastTotalUsage: initTotal ? { ...initTotal } : null,
    turnCompletedCount: 0, sawCompacted: false, reviewMode: false, droppedLegacyCount: 0,
    compactTracker: createCompactUsageTracker({ threadId }), lastCompaction: null, postCompactActualUsageSeen: false,
    logDir, diffDir, workspace: String(workspace || CFG.workspace || ""), onLegacyLeak,
    suppressReportedContextWindow: Boolean(suppressReportedContextWindow),
    knownContextWindow: Math.max(0, Math.floor(Number(knownContextWindow) || 0)),
    proxyPort: Number(proxyPort) || 0, providerId: String(providerId || ""), payloadTooLargeError: null,
  };
}

const patchIndexKey = (tid, turnId, itemId) => `${String(tid || "")}\0${String(turnId || "")}\0${String(itemId || "")}`;

function wakeFileChangeWaiters(state, id) {
  const fns = id && state?.pendingFileChangeWaiters?.get(id);
  if (!fns) return;
  state.pendingFileChangeWaiters.delete(id);
  for (const fn of fns) { try { fn(); } catch { /* 忽略唤醒回调异常 */ } }
}

export function wakeAllFileChangeWaiters(state) {
  const map = state?.pendingFileChangeWaiters;
  if (!map || !map.size) return;
  const all = [...map.values()].flat();
  map.clear();
  for (const fn of all) { try { fn(); } catch { /* 忽略唤醒回调异常 */ } }
}

function resolveFileChangeKey(params, state) {
  const p = params && typeof params === "object" ? params : {};
  const itemId = String(p.itemId || "");
  const expTid = p.threadId != null && String(p.threadId) !== "" ? String(p.threadId) : "";
  const expTurnRaw = p.turnId != null && String(p.turnId) !== "" ? String(p.turnId) : "";
  const expTurn = expTurnRaw || (!expTid || !state?.threadId || expTid === String(state.threadId) ? String(state?.turnId || "") : "");
  return { p, itemId, expTid, expTurnRaw, expTurn, key: patchIndexKey(expTid || String(state?.threadId || ""), expTurn, itemId) };
}

export function isFileChangeTombstoned(params, state) {
  const { itemId, key } = resolveFileChangeKey(params, state);
  return Boolean(itemId && state?.pendingFileChanges?.get(key)?.tombstoned);
}

function recordPendingFileChange(state, id, changes, startedAtMs = Date.now(), status = "inProgress", done = false, opts = {}) {
  if (!id || !state?.pendingFileChanges) return;
  const tid = String(opts.threadId ?? state.threadId ?? ""), turnId = String(opts.turnId ?? state.turnId ?? "");
  const key = patchIndexKey(tid, turnId, id), prev = state.pendingFileChanges.get(key);
  if (prev?.tombstoned && !done) return;
  const incoming = Array.isArray(changes) ? changes : [];
  const nextChanges = done ? [] : (opts.replace || incoming.length > 0 ? incoming : (prev && !prev.tombstoned && prev.changes.length > 0 ? prev.changes : []));
  state.pendingFileChanges.set(key, { threadId: tid, turnId, itemId: id, changes: nextChanges, startedAtMs: prev?.startedAtMs ?? startedAtMs, status: done ? "completed" : status, tombstoned: Boolean(done) });
  if (nextChanges.length > 0 || done) wakeFileChangeWaiters(state, id);
}

/** #66955：按 (threadId, turnId, itemId) 复合键补全 diff；已完结墓碑永远优先于显式 changes，绝不跨轮复用 */
export function enrichFileChangeApproval(params, state) {
  const { p, itemId, expTid, expTurnRaw, key } = resolveFileChangeKey(params, state), map = state?.pendingFileChanges;
  const cached = itemId && map ? map.get(key) : null;
  if (cached?.tombstoned) return { ...p, changes: [], missingDiff: true, diffEnriched: false, tombstoned: true };
  if (Array.isArray(p.changes) && p.changes.length > 0) return { ...p, changes: p.changes, missingDiff: false, diffEnriched: false };
  if (!itemId || !map) return { ...p, changes: [], missingDiff: true, diffEnriched: false };
  if (cached && cached.changes?.length > 0) return { ...p, changes: cached.changes, missingDiff: false, diffEnriched: true };
  if (!expTid && !expTurnRaw && !cached) {
    let sub = null, seen = 0;
    for (const e of map.values()) {
      if (!e || e.itemId !== itemId || (state.threadId && e.threadId === String(state.threadId))) continue;
      seen++;
      if (e.tombstoned || !e.changes?.length || seen > 1) { sub = null; break; }
      sub = e;
    }
    if (sub) return { ...p, changes: sub.changes, missingDiff: false, diffEnriched: true };
  }
  return { ...p, changes: [], missingDiff: true, diffEnriched: false };
}

function emitPlainText(state, emit, delta, itemId = "") {
  if (typeof delta !== "string" || !delta.length) return;
  state.text += delta;
  const last = state.segments[state.segments.length - 1];
  if (last && last.type === "text" && !last._planId) last.text += delta;
  else state.segments.push({ type: "text", text: delta });
  emit({ type: "text_delta", text: delta, ...(itemId ? { itemId } : {}) });
}

function appendPlanText(state, delta, itemId = "") {
  if (typeof delta !== "string" || !delta.length) return;
  const key = String(itemId || "__plan__");
  state.planText += delta;
  state.itemPlanStreamed.set(key, (state.itemPlanStreamed.get(key) || "") + delta);
  const last = state.segments[state.segments.length - 1];
  if (last && last.type === "plan" && last._planId === key) last.text += delta;
  else { const seg = { type: "plan", text: delta, _planId: key }; state.segments.push(seg); state.itemPlanSeg.set(key, seg); }
}

/** 轻量流式 <think>/<thinking>/<thought> 兜底切分：直通 /v1/responses 未经 Chat Codec 时也能路由内联思考 */
function appendText(state, emit, delta, itemId = "") {
  if (typeof delta !== "string" || !delta.length) return;
  const key = itemId || "__default__";
  let entry = state.itemThinkSplits?.get(key);
  if (!entry) {
    entry = { emit, splitter: null };
    entry.splitter = createThinkTagSplitter({
      onReasoning: (t) => appendThinking(state, entry.emit, t, itemId),
      onText: (t) => emitPlainText(state, entry.emit, t, itemId),
    });
    state.itemThinkSplits?.set(key, entry);
  } else entry.emit = emit;
  entry.splitter.feed(delta);
}

function flushThinkSplit(state, emit, itemId = "") {
  const map = state.itemThinkSplits;
  if (!map || !map.size) return;
  for (const k of itemId ? [itemId] : [...map.keys()]) {
    const entry = map.get(k);
    if (!entry) continue;
    entry.emit = emit;
    entry.splitter.flush();
    map.delete(k);
  }
}

function appendThinking(state, emit, delta, itemId = "") {
  if (typeof delta !== "string" || !delta.length) return;
  state.thinking += delta;
  const last = state.segments[state.segments.length - 1];
  if (last && last.type === "thinking") last.thinking += delta;
  else state.segments.push({ type: "thinking", thinking: delta });
  emit({ type: "thinking_delta", text: delta, ...(itemId ? { itemId } : {}) });
}

function redactToolInput(val, depth = 0) {
  if (val == null) return val;
  if (depth > 4) return "[REDACTED_DEPTH]";
  if (typeof val === "string") return redactLiveOutput(val);
  if (Array.isArray(val)) return val.map((x) => redactToolInput(x, depth + 1));
  if (typeof val === "object") return Object.fromEntries(Object.entries(val).map(([k, v]) => [k, redactToolInput(v, depth + 1)]));
  return val;
}

function ensureToolStart(state, emit, id, name, input = {}, kind = "tool") {
  let rec = state.tools.get(id);
  if (!rec) {
    const safeInput = redactToolInput(input);
    rec = { id, name, kind, input: safeInput, output: "", done: false, isError: false, cancelled: false, totalBytes: 0, omittedBytes: 0, degraded: false, redactState: { pending: "" } };
    state.tools.set(id, rec);
    state.segments.push({ type: "tool_use", id, name, kind, input: safeInput, status: "in_progress", result: null });
    emit({ type: "tool_use", id, name, kind, input: safeInput });
  }
  return rec;
}

function finishTool(state, emit, id, { name = "tool", kind = "tool", input = {}, output = "", status = "completed" } = {}) {
  const rec = ensureToolStart(state, emit, id, name, input, kind);
  const cancelled = status === "declined" || status === "cancelled" || status === "canceled", isError = status === "failed" || status === "error";
  if (rec.done && !(rec.isError && cancelled)) return rec;
  if (rec.redactState?.pending) {
    const flushed = redactCommandDelta("", rec.redactState, { flush: true });
    if (flushed) applyOutputBackpressure(rec, flushed, { logDir: state.logDir, threadId: state.threadId, alreadyRedacted: true });
  }
  const cleanOut = output ? redactLiveOutput(typeof output === "string" ? output : safeStr(output)) : "";
  if (cleanOut && (!rec.output || cleanOut.length > rec.output.length)) {
    const bp = applyOutputBackpressure({ ...rec, output: "", totalBytes: 0, degraded: false }, cleanOut, { logDir: state.logDir, threadId: state.threadId, alreadyRedacted: true });
    Object.assign(rec, { output: bp.output, omittedBytes: bp.omittedBytes, degraded: bp.degraded, logFilePath: bp.logFilePath });
  } else if (rec.output) rec.output = redactLiveOutput(rec.output);
  Object.assign(rec, { done: true, cancelled, isError });
  const seg = state.segments.find((s) => s.type === "tool_use" && s.id === id);
  if (seg) { seg.status = cancelled ? "cancelled" : isError ? "error" : "done"; seg.result = { text: rec.output, ok: !isError, is_error: isError, cancelled }; }
  emit({ type: "tool_result", id, name: rec.name, text: rec.output, ok: !isError, is_error: isError, cancelled, ...(rec.degraded ? { omittedBytes: rec.omittedBytes, logFilePath: rec.logFilePath } : {}) });
  return rec;
}

/** 映射全部 19 种 ThreadItem 变体（started / completed） */
export function translateThreadItem(phase, item, state, emit, meta = {}) {
  if (!item || typeof item !== "object" || typeof item.type !== "string") return false;
  const id = String(item.id || `item_${state.segments.length}`);
  const done = phase === "completed";

  switch (item.type) {
    case "userMessage":
      if (done) emit({ type: "user_message", id, clientId: item.clientId || null, content: item.content ?? [] });
      return true;
    case "hookPrompt":
      emit({ type: "note", kind: "hook_prompt", id, fragments: Array.isArray(item.fragments) ? item.fragments : [] });
      return true;
    case "agentMessage": {
      const full = typeof item.text === "string" ? item.text : "", prev = state.itemTextStreamed.get(id) || "";
      if (full.length > prev.length && full.startsWith(prev)) { state.itemTextStreamed.set(id, full); appendText(state, emit, full.slice(prev.length), id); }
      else if (done && full && !prev) { state.itemTextStreamed.set(id, full); appendText(state, emit, full, id); }
      if (done) flushThinkSplit(state, emit, id);
      return true;
    }
    case "functionCallOutput": {
      const name = String(item.name || "function");
      const input = item.arguments && typeof item.arguments === "object" ? item.arguments : (item.callId ? { callId: item.callId } : {});
      if (!done) ensureToolStart(state, emit, id, name, input, "function");
      else {
        const st = (item.isError === true || item.is_error === true || item.success === false) ? "failed" : String(item.status || "completed");
        finishTool(state, emit, id, { name, kind: "function", input, output: safeStr(item.output, CMD_MEM_CAP_BYTES), status: st });
      }
      return true;
    }
    case "plan": {
      const text = typeof item.text === "string" ? item.text : "", prev = state.itemPlanStreamed.get(id) || "";
      if (text.length > prev.length && text.startsWith(prev)) appendPlanText(state, text.slice(prev.length), id);
      else if (done && text !== prev) {
        state.itemPlanStreamed.set(id, text);
        const idxs = [];
        for (let i = 0; i < state.segments.length; i++) if (state.segments[i]?._planId === id) idxs.push(i);
        if (text) {
          if (idxs.length) {
            const keep = idxs[idxs.length - 1];
            state.segments[keep].text = text;
            for (let j = idxs.length - 2; j >= 0; j--) state.segments.splice(idxs[j], 1);
            state.itemPlanSeg.set(id, state.segments[keep - (idxs.length - 1)]);
          } else { const s = { type: "plan", text, _planId: id }; state.segments.push(s); state.itemPlanSeg.set(id, s); }
        } else if (idxs.length) {
          for (let j = idxs.length - 1; j >= 0; j--) state.segments.splice(idxs[j], 1);
          state.itemPlanSeg.delete(id);
        }
        state.planText = state.segments.filter((s) => s?.type === "plan" || s?._planId).map((s) => s.text).filter(Boolean).join("\n\n");
      }
      emit({ type: "plan", id, text, status: done ? "completed" : "in_progress" });
      return true;
    }
    case "reasoning": {
      const sumText = (Array.isArray(item.summary) ? item.summary : []).map((x) => (typeof x === "string" ? x : safeStr(x?.text ?? ""))).filter(Boolean).join("\n\n");
      const bodyText = (Array.isArray(item.content) ? item.content : []).map((x) => (typeof x === "string" ? x : safeStr(x?.text ?? ""))).filter(Boolean).join("\n");
      const parts = [sumText, bodyText].filter(Boolean).join("\n\n"), prev = state.itemReasoningStreamed.get(id) || "";
      if (parts.length > prev.length && parts.startsWith(prev)) { state.itemReasoningStreamed.set(id, parts); appendThinking(state, emit, parts.slice(prev.length), id); }
      else if (done && parts && !prev) { state.itemReasoningStreamed.set(id, parts); appendThinking(state, emit, parts, id); }
      else if (!done && !parts && !prev) { state.activeReasoningItems?.add(id); emit({ type: "thinking", itemId: id, text: "", status: "running" }); }
      if (done && state.activeReasoningItems?.delete(id) && !state.itemReasoningStreamed.get(id)) emit({ type: "discard_partial", think: true, itemId: id, emptyOnly: true });
      return true;
    }
    case "commandExecution": {
      const input = { command: Array.isArray(item.command) ? formatCommandArgv(item.command) : (item.command || ""), cwd: item.cwd || "", processId: item.processId || null };
      if (!done) ensureToolStart(state, emit, id, "Bash", input, "execute");
      else finishTool(state, emit, id, { name: "Bash", kind: "execute", input, output: safeStr(item.aggregatedOutput ?? ""), status: String(item.status || "completed") });
      return true;
    }
    case "fileChange": {
      const changes = Array.isArray(item.changes) ? item.changes : [];
      recordPendingFileChange(state, id, changes, item.startedAtMs || Date.now(), item.status || (done ? "completed" : "inProgress"), done, { threadId: meta.threadId ?? state.threadId, turnId: meta.turnId ?? state.turnId });
      const rawDiff = changes.map((c) => safeStr(c?.diff || c?.patch || "")).filter(Boolean).join("\n");
      const degraded = rawDiff ? degradeDiffPayload(rawDiff, { diffDir: state.diffDir, turnId: state.turnId || id }) : null;
      const input = { files: changes.map((c) => c?.path || c?.filePath || "").filter(Boolean), changeCount: changes.length, ...(degraded ? { diffTier: degraded.tier } : {}) };
      if (!done) ensureToolStart(state, emit, id, "ApplyPatch", input, "edit");
      else {
        const out = degraded?.mode === "full" ? degraded.diff : JSON.stringify(degraded?.files || input.files);
        finishTool(state, emit, id, { name: "ApplyPatch", kind: "edit", input, output: out, status: String(item.status || "completed") });
      }
      return true;
    }
    case "mcpToolCall": {
      const name = `mcp:${item.server || "server"}/${item.tool || "tool"}`;
      const input = item.arguments && typeof item.arguments === "object" ? item.arguments : {};
      if (!done) ensureToolStart(state, emit, id, name, input, "mcp");
      else finishTool(state, emit, id, { name, kind: "mcp", input, output: safeStr(item.error ?? item.result ?? "", CMD_MEM_CAP_BYTES), status: String(item.status || (item.error ? "failed" : "completed")) });
      return true;
    }
    case "dynamicToolCall": {
      const name = item.namespace ? `${item.namespace}.${item.tool || "tool"}` : String(item.tool || "dynamic_tool");
      const input = item.arguments && typeof item.arguments === "object" ? item.arguments : {};
      if (!done) ensureToolStart(state, emit, id, name, input, "dynamic");
      else finishTool(state, emit, id, { name, kind: "dynamic", input, output: safeStr(item.contentItems ?? "", CMD_MEM_CAP_BYTES), status: item.success === false ? "failed" : String(item.status || "completed") });
      return true;
    }
    case "collabAgentToolCall": {
      const name = String(item.tool || "collab_agent");
      const input = { senderThreadId: item.senderThreadId || "", receiverThreadIds: item.receiverThreadIds || [], prompt: item.prompt || "", model: item.model || "" };
      if (!done) {
        ensureToolStart(state, emit, id, name, input, "subagent");
        state.subagents.set(id, { id, tool: name, status: "running", receivers: input.receiverThreadIds, startedAt: Date.now() });
        emit({ type: "ag", k: "spawn", id, name, receivers: input.receiverThreadIds });
      } else {
        const status = String(item.status || "completed");
        finishTool(state, emit, id, { name, kind: "subagent", input, output: safeStr(item.agentsStates ?? "", CMD_MEM_CAP_BYTES), status });
        const rec = state.subagents.get(id);
        if (rec) rec.status = status === "failed" ? "failed" : "done";
        emit({ type: "ag", k: "done", id, name, status: status === "failed" ? "failed" : "done" });
      }
      return true;
    }
    case "subAgentActivity":
      emit({ type: "ag", k: "activity", id, agentThreadId: item.agentThreadId || "", kind: item.kind || "", model: item.model || "", agentPath: item.agentPath || "" });
      return true;
    case "webSearch": {
      const input = { query: item.query || "", action: item.action || null };
      if (!done) ensureToolStart(state, emit, id, "WebSearch", input, "search");
      else finishTool(state, emit, id, { name: "WebSearch", kind: "search", input, output: safeStr(item.results ?? "", CMD_MEM_CAP_BYTES), status: "completed" });
      return true;
    }
    case "imageView": {
      const input = { path: item.path || "" };
      if (!done) ensureToolStart(state, emit, id, "ImageView", input, "read");
      else finishTool(state, emit, id, { name: "ImageView", kind: "read", input, output: item.path || "", status: "completed" });
      return true;
    }
    case "sleep": {
      const input = { durationMs: Number(item.durationMs) || 0 };
      if (!done) ensureToolStart(state, emit, id, "Sleep", input, "wait");
      else finishTool(state, emit, id, { name: "Sleep", kind: "wait", input, output: `${input.durationMs}ms`, status: "completed" });
      return true;
    }
    case "imageGeneration":
      return handleImageGenerationItem(item, { done, id, state, emit, ensureToolStart, finishTool, flushThinkSplit, emitPlainText });
    case "enteredReviewMode": state.reviewMode = true; emit({ type: "review_mode", active: true, id, review: item.review || null }); return true;
    case "exitedReviewMode": state.reviewMode = false; emit({ type: "review_mode", active: false, id, review: item.review || null }); return true;
    case "contextCompaction": {
      const turnId = String(meta.turnId ?? state.turnId ?? "");
      const thrId = String(meta.threadId ?? state.threadId ?? "");
      if (!done) {
        const res = state.compactTracker?.onItemStarted(item, turnId, thrId);
        if (res && !res.accepted) return false;
        emit({ type: "compact", id, status: "running" });
      } else {
        const res = state.compactTracker ? state.compactTracker.onItemCompleted(item, turnId, thrId) : { accepted: true, completed: true, post: null, estimated: false, usageSource: "unknown", summary: "", prePhaseTokens: null };
        if (res.accepted && res.completed && !res.duplicate) applyCompactedOutcomeToState(state, emit, id, res);
        else if (res && !res.accepted && (res.kind === "wrong_turn" || res.kind === "wrong_thread")) return false;
      }
      return true;
    }
    default:
      return false;
  }
}

/** 翻译 Codex app-server ServerNotification 到网关事件 */
export function translateCodexNotification(method, params, state, emit) {
  if (!state || typeof emit !== "function") return false;
  const m = String(method || "");
  if (isOptedOutLegacyNotification(m)) {
    state.droppedLegacyCount++;
    try { state.onLegacyLeak?.(m); } catch { /* 告警回调异常忽略 */ }
    log(`[codex-events] 丢弃漏网旧通知: ${m}`);
    return false;
  }
  syncCompactTrackerContext(state);
  const p = params && typeof params === "object" ? params : {};
  const notifTid = p.threadId ?? p.thread_id ?? p.thread?.id;
  if (state.threadId && notifTid && String(notifTid) !== state.threadId) {
    if ((m === "item/started" || m === "item/completed") && p.item?.type === "fileChange" && p.item.id) {
      recordPendingFileChange(state, String(p.item.id), p.item.changes, p.item.startedAtMs || Date.now(), p.item.status || (m === "item/completed" ? "completed" : "inProgress"), m === "item/completed", { threadId: String(notifTid), turnId: String(p.turnId || "") });
    } else if (m === "item/fileChange/patchUpdated" && p.itemId && Array.isArray(p.changes)) {
      recordPendingFileChange(state, String(p.itemId), p.changes, Date.now(), "inProgress", false, { threadId: String(notifTid), turnId: String(p.turnId || ""), replace: true });
    }
    return false;
  }

  switch (m) {
    case "item/started": return translateThreadItem("started", p.item, state, emit, { threadId: p.threadId ?? state.threadId, turnId: p.turnId ?? state.turnId });
    case "item/completed": return translateThreadItem("completed", p.item, state, emit, { threadId: p.threadId ?? state.threadId, turnId: p.turnId ?? state.turnId });
    case "item/agentMessage/delta": {
      const id = String(p.itemId || ""), d = typeof p.delta === "string" ? p.delta : "";
      if (d) { if (id) state.itemTextStreamed.set(id, (state.itemTextStreamed.get(id) || "") + d); appendText(state, emit, d, id); }
      return true;
    }
    case "item/reasoning/summaryPartAdded": {
      const id = String(p.itemId || ""), idx = Number(p.summaryIndex ?? p.summary_index ?? 0);
      if (id && idx > 0) {
        const prev = state.itemReasoningStreamed.get(id) || "";
        if (prev && !prev.endsWith("\n\n")) { const sep = prev.endsWith("\n") ? "\n" : "\n\n"; state.itemReasoningStreamed.set(id, prev + sep); appendThinking(state, emit, sep, id); }
      }
      return true;
    }
    case "item/reasoning/summaryTextDelta":
    case "item/reasoning/textDelta": {
      const id = String(p.itemId || ""), d = typeof p.delta === "string" ? p.delta : "";
      if (d) { if (id) state.itemReasoningStreamed.set(id, (state.itemReasoningStreamed.get(id) || "") + d); appendThinking(state, emit, d, id); }
      return true;
    }
    case "item/plan/delta": {
      const id = String(p.itemId || ""), d = typeof p.delta === "string" ? p.delta : "";
      if (d) { appendPlanText(state, d, id); emit({ type: "plan_delta", itemId: id, text: d }); }
      return true;
    }
    case "item/commandExecution/outputDelta": {
      const id = String(p.itemId || "");
      const d = typeof p.delta === "string" ? p.delta : "";
      if (!id || !d) return false;
      const rec = ensureToolStart(state, emit, id, "Bash", {}, "execute");
      if (rec.done) return false;
      const cleanDelta = redactCommandDelta(d, rec.redactState);
      if (!cleanDelta) return true;
      const bp = applyOutputBackpressure(rec, cleanDelta, { logDir: state.logDir, threadId: state.threadId, alreadyRedacted: true });
      emit({ type: "tool_update", id, output: bp.degraded ? bp.output : cleanDelta, replace: bp.degraded, degraded: bp.degraded, omittedBytes: bp.omittedBytes, logFilePath: bp.logFilePath });
      return true;
    }
    case "item/fileChange/patchUpdated": { const id = String(p.itemId || ""); if (id && Array.isArray(p.changes)) recordPendingFileChange(state, id, p.changes, Date.now(), "inProgress", false, { threadId: p.threadId ?? state.threadId, turnId: p.turnId ?? state.turnId, replace: true }); return true; }
    case "item/mcpToolCall/progress": emit({ type: "tool_progress", id: String(p.itemId || ""), message: safeStr(p.message || "", 512) }); return true;
    case "turn/started": {
      const mainThr = !p.threadId || !state.threadId || String(p.threadId) === state.threadId;
      if (mainThr && state.turnCompletedCount > 0 && state.lastTotalUsage) state.turnBaseTotalUsage = { ...state.lastTotalUsage };
      if (mainThr && p.turn?.id) {
        state.turnId = String(p.turn.id);
        state.compactTracker?.onTurnStarted(state.turnId, { allowTurnSwitch: true });
      }
      emit({ type: "turn_start", threadId: p.threadId || state.threadId, turnId: String(p.turn?.id || state.turnId) });
      return true;
    }
    case "turn/completed": {
      flushThinkSplit(state, emit);
      wakeAllFileChangeWaiters(state);
      const st = String(p.turn?.status || "completed");
      const stLow = st.toLowerCase();
      if ((stLow === "failed" || stLow === "interrupted" || stLow === "cancelled" || stLow === "canceled" || p.turn?.error)
        && (!state.compactTracker || state.compactTracker.turnMatches(String(p.turn?.id || "")))) {
        state.compactTracker?.reset();
        state.sawCompacted = false;
        state.lastCompaction = null;
      }
      if (!p.threadId || !state.threadId || String(p.threadId) === state.threadId) state.turnCompletedCount = (state.turnCompletedCount || 0) + 1;
      emit({ type: "turn_done", threadId: p.threadId || state.threadId, turnId: String(p.turn?.id || state.turnId), status: st, error: p.turn?.error || null });
      return true;
    }
    case "turn/plan/updated": emit({ type: "plan_steps", threadId: p.threadId || state.threadId, turnId: String(p.turnId || ""), explanation: p.explanation || null, plan: Array.isArray(p.plan) ? p.plan : [] }); return true;
    case "turn/diff/updated": { const deg = degradeDiffPayload(typeof p.diff === "string" ? p.diff : "", { diffDir: state.diffDir, turnId: p.turnId || state.turnId }); emit({ type: "diff_updated", threadId: p.threadId || state.threadId, turnId: String(p.turnId || ""), ...deg }); return true; }
    case "thread/tokenUsage/updated": {
      const tu = p.tokenUsage || {}, last = tu.last || {}, total = tu.total || {};
      const reportedWin = Number(tu.modelContextWindow);
      const ctxWin = state.suppressReportedContextWindow ? (state.knownContextWindow || 0)
        : (Number.isFinite(reportedWin) && reportedWin > 0 ? reportedWin : (state.knownContextWindow || 0));
      const turnId = String(p.turnId ?? p.turn_id ?? state.turnId ?? "");
      const thrId = String(notifTid ?? state.threadId ?? "");
      const cmpRes = state.compactTracker?.onTokenUsage(tu, turnId, thrId);
      if (cmpRes?.kind === "wrong_turn" || cmpRes?.kind === "wrong_thread") return false;
      if (cmpRes?.kind === "replay_ignored" || cmpRes?.kind === "ignored" || (cmpRes?.isRecompute && (cmpRes.kind === "candidate" || cmpRes.kind === "ambiguous"))) return true;
      if (cmpRes?.kind === "post" && cmpRes.isRecompute) {
        const nextU = { ...(state.usage || {}), context_tokens: cmpRes.tokens, context_estimated: true, ...(ctxWin > 0 ? { context_window: ctxWin } : {}) };
        delete nextU.context_unknown;
        state.usage = nextU;
        if (state.lastCompaction) Object.assign(state.lastCompaction, { post: cmpRes.tokens, estimated: true, usageSource: "estimated" });
        emit({ type: "usage", contextTokens: cmpRes.tokens, outputTokens: Number(nextU.output_tokens) || 0, estimated: true, ...(ctxWin > 0 ? { contextWindow: ctxWin } : {}) });
        return true;
      }
      const lastCtx = extractLastContextTokens(tu);
      const curTotal = normUsageSnap(total), curLast = normUsageSnap(last);
      let delta;
      if (curTotal) {
        if (!state.turnBaseTotalUsage) state.turnBaseTotalUsage = curLast ? subUsage(curTotal, curLast) : { ...ZERO_USAGE };
        if (curTotal.inputTokens < state.turnBaseTotalUsage.inputTokens || curTotal.outputTokens < state.turnBaseTotalUsage.outputTokens) state.turnBaseTotalUsage = { ...ZERO_USAGE };
        delta = subUsage(curTotal, state.turnBaseTotalUsage);
        state.lastTotalUsage = curTotal;
      } else delta = curLast || { ...ZERO_USAGE };
      const cachedIn = Math.max(0, delta.cachedInputTokens);
      const prevCtx = Number.isFinite(Number(state.usage?.context_tokens)) ? Number(state.usage.context_tokens) : null;
      const effCtx = lastCtx !== null ? lastCtx : prevCtx;
      const usage = {
        input_tokens: Math.max(0, delta.inputTokens - cachedIn), cache_read_input_tokens: cachedIn,
        cache_creation_input_tokens: Math.max(0, delta.cacheWriteInputTokens),
        output_tokens: Math.max(0, delta.outputTokens), reasoning_output_tokens: Math.max(0, delta.reasoningOutputTokens),
        ...(effCtx !== null ? { context_tokens: effCtx } : { context_unknown: true }),
        ...(lastCtx === null && state.usage?.context_estimated ? { context_estimated: true } : {}),
        ...(ctxWin > 0 ? { context_window: ctxWin } : {}),
      };
      if (cmpRes?.kind === "post" && !cmpRes.isRecompute) {
        state.postCompactActualUsageSeen = true;
        if (state.lastCompaction && lastCtx !== null) Object.assign(state.lastCompaction, { post: lastCtx, estimated: false, usageSource: "actual" });
      }
      state.usage = usage;
      emit({ type: "usage", ...(effCtx !== null ? { contextTokens: effCtx } : {}), outputTokens: usage.output_tokens, ...(lastCtx === null && state.usage?.context_estimated ? { estimated: true } : {}), ...(ctxWin > 0 ? { contextWindow: ctxWin } : {}) });
      return true;
    }
    case "account/rateLimits/updated": emit({ type: "rate_limits", ...(noteCodexRateLimits(p) || {}) }); return true;
    case "warning": case "configWarning": {
      const msg = redactLiveOutput(safeStr(p.message ?? p.summary ?? p.warning ?? p, 1000)), detail = p.details ? redactLiveOutput(safeStr(p.details, 500)) : "";
      emit({ type: "note", kind: "warning", message: detail ? `${msg} (${detail})` : msg }); return true;
    }
    case "thread/status/changed": {
      const stType = typeof p.status === "string" ? p.status : String(p.status?.type || "unknown");
      const flags = Array.isArray(p.status?.activeFlags) ? p.status.activeFlags.join(",") : "";
      log(`[codex-events] thread/status/changed: ${redactLiveOutput(stType)}${flags ? ` [${redactLiveOutput(flags)}]` : ""}`);
      if (stType === "systemError") emit({ type: "note", kind: "warning", message: redactLiveOutput(safeStr(p.status?.message ?? p.message ?? "Codex 线程系统错误", 500)) });
      return true;
    }
    case "item/autoApprovalReview/started": case "item/autoApprovalReview/completed":
      log(`[codex-events] ${m}: item=${redactLiveOutput(safeStr(p.itemId || p.id || "", 80))}`); return true;
    case "item/fileChange/outputDelta": case "item/commandExecution/terminalInteraction":
    case "thread/started": case "thread/closed": case "thread/name/updated": case "serverRequest/resolved":
      return true;
    case "thread/compacted": {
      const turnId = String(p.turnId ?? p.turn_id ?? state.turnId ?? "");
      const thrId = String(notifTid ?? state.threadId ?? "");
      const res = state.compactTracker?.onThreadCompacted(p, turnId, thrId);
      if (res?.kind === "wrong_turn" || res?.kind === "wrong_thread") return false;
      if (res?.accepted && res.completed) {
        if (!res.duplicate) applyCompactedOutcomeToState(state, emit, String(p.id || "compacted"), res);
        else if (res.postUpdated) syncCompactedPostUpdateToState(state, emit, res, Number(state.usage?.context_window) || state.knownContextWindow || 0);
      } else state.sawCompacted = true;
      return true;
    }
    case "error": {
      const c413 = classifyCodex413Error(p, { proxyPort: state.proxyPort, providerId: state.providerId });
      if (c413.is413) {
        const errEv = { type: "error", code: "CODEX_PAYLOAD_TOO_LARGE", kind: "payload_too_large", willRetry: false, source: c413.source, limitBytes: c413.limitBytes, actualBytes: c413.actualBytes, recoveryAvailable: true, message: c413.humanMessage, codexErrorInfo: p.error?.codexErrorInfo || null, authExpired: false };
        state.payloadTooLargeError = errEv; emit(errEv); return true;
      }
      emit({ type: "error", willRetry: !!p.willRetry, message: redactLiveOutput(safeStr(p.error?.message ?? p.message ?? "Codex error", 1000)), codexErrorInfo: p.error?.codexErrorInfo || null, authExpired: isCodexAuthError(p) });
      return true;
    }
    default:
      if (m.startsWith("item/") || m.startsWith("turn/") || m.startsWith("thread/")) log(`[codex-events] 未识别通知: ${redactLiveOutput(m.slice(0, 120))}`);
      return false;
  }
}
