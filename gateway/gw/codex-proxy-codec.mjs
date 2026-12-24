// ─────────────────────────────────────────────────────────────────────
//  codex-proxy-codec.mjs —— Responses API ↔ Chat Completions 双向协议编解码（L1，codex 引擎族）
//  支持 18 种 ResponseItem、apply_patch custom 工具双向还原、消息邻接修复、
//  硬化内联思考拆分、多形态 reasoning Delta 及 Chat SSE/JSON → Responses SSE 状态机。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import {
  appendAssistantToolCall, convertContentItems, convertTools,
  normalizeChatMessages, qualifyName, stringifyToolOutput,
} from "./codex-proxy-normalize.mjs";
import { createThinkTagSplitter, extractDeltaParts } from "./codex-proxy-think.mjs";

export { stringifyToolOutput };

export class HttpError extends Error { constructor(status, message, code = "proxy_error") { super(message); this.status = status; this.code = code; } }
export class BadRequest extends HttpError { constructor(message) { super(400, message, "invalid_request_error"); } }

export const STRIP_CODEX_HEADERS = new Set([
  "x-codex-exclude", "x-codex-exclude-stream-fields", "x-codex-beta-features", "x-codex-turn-state",
  "x-codex-routing-hint", "x-codex-installation-id", "x-openai-subagent", "x-openai-memgen-request",
  "x-openai-internal-codex-responses-lite", "x-client-request-id", "openai-beta",
  "x-responsesapi-include-timing-metrics", "authorization", "proxy-authorization", "host",
  "connection", "content-length", "transfer-encoding", "accept-encoding",
]);
const STRIPPED_ITEMS = new Set([
  "local_shell_call", "tool_search_call", "tool_search_output", "web_search_call", "image_generation_call",
  "context_compaction", "compaction_trigger", "configuration_update", "ghost_snapshot", "item_reference",
]);
const EFFORT_STEP_DOWN = Object.freeze({
  persistent: "max",
  ultra: "max",
  max: "xhigh",
  xhigh: "high",
  high: "medium",
});
/** 渐进式推理力度降级表（仅在上游实际拒收高档位或命中分值负缓存时逐级下探，默认绝不静默截断） */
export function stepDownReasoningEffort(val) {
  const k = String(val || "").trim().toLowerCase();
  return Object.prototype.hasOwnProperty.call(EFFORT_STEP_DOWN, k) ? EFFORT_STEP_DOWN[k] : null;
}
const DEEPSEEK_NON_REASONING_RE = /(?:^|\/)deepseek[-_]?chat$/i;
const KEEPALIVE_DATA_RE = /^(?:ping|pong|keep[-_]?alive|heartbeat|ok|:.*)$/i;
const KEEPALIVE_EVENT_RE = /^(?:ping|pong|keep[-_]?alive|heartbeat)$/;
const REASONING_ON_TOOLS_MODEL_RE = /(?:^|[/:_.\s-])(?:deepseek(?:$|[-_/.a-z0-9]*)|ds[-_][a-z0-9._-]+|qwq|kimi[-_/]?k2\.5|glm[-_/]?4\.7)/i;
const REMEMBERED_REASONING_MODELS = new Set();

const isObj = (v) => v !== null && typeof v === "object" && !Array.isArray(v);
const toNonNegInt = (n) => (Number.isFinite(n) && n >= 0 ? Math.trunc(n) : 0);
const reasoningMemoryKey = (providerId, model) => {
  const m = String(model || "").trim().toLowerCase();
  return m ? `${String(providerId || "").trim().toLowerCase()}::${m}` : "";
};
export function rememberModelReasoning(providerIdOrModel, maybeModel) {
  const hasTwo = maybeModel !== undefined;
  const key = reasoningMemoryKey(hasTwo ? providerIdOrModel : "", hasTwo ? maybeModel : providerIdOrModel);
  if (!key) return false;
  if (REMEMBERED_REASONING_MODELS.size >= 512) REMEMBERED_REASONING_MODELS.clear();
  REMEMBERED_REASONING_MODELS.add(key);
  return true;
}
export function hasRememberedModelReasoning(providerId, model) {
  const key = reasoningMemoryKey(providerId, model);
  return Boolean(key) && (REMEMBERED_REASONING_MODELS.has(key) || (Boolean(providerId) && REMEMBERED_REASONING_MODELS.has(reasoningMemoryKey("", model))));
}
export function clearRememberedModelReasoning() { REMEMBERED_REASONING_MODELS.clear(); }
export function modelRequiresReasoningOnTools(model, { providerId = "", seenReasoning = false } = {}) {
  if (seenReasoning) return true;
  const m = String(model || "").trim();
  return Boolean(m) && (REASONING_ON_TOOLS_MODEL_RE.test(m) || hasRememberedModelReasoning(providerId, m));
}

/** 仅在上游明确返回容量过载码时保留 server_is_overloaded，避免 codex 吞掉真实错误消息 */
function resolveUpstreamErrorCode(errObj) {
  const rawCode = typeof errObj?.code === "string" ? errObj.code.trim() : (errObj?.code != null ? String(errObj.code).trim() : "");
  const rawType = typeof errObj?.type === "string" ? errObj.type.trim() : "";
  if (rawCode === "server_is_overloaded" || rawCode === "overloaded_error" || rawType === "overloaded_error") {
    return "server_is_overloaded";
  }
  return rawCode || rawType || "upstream_error";
}

/** 剥离 Codex 专有与代理鉴权头，仅保留转发上游所需的洁净头 */
export function sanitizeUpstreamHeaders(inHeaders, upstreamApiKey, { wireApi = "chat", stream = true } = {}) {
  const out = { "content-type": "application/json", accept: stream ? "text/event-stream, application/json" : "application/json", "accept-encoding": "identity" };
  if (upstreamApiKey) out.authorization = `Bearer ${upstreamApiKey}`;
  if (wireApi === "responses" && isObj(inHeaders)) {
    for (const [rawKey, val] of Object.entries(inHeaders)) {
      if (val == null) continue;
      const k = rawKey.toLowerCase();
      if (STRIP_CODEX_HEADERS.has(k) || k.startsWith("x-oai-attestation-")) continue;
      if (k === "user-agent" || k === "openai-organization" || k === "openai-project") out[k] = Array.isArray(val) ? val.join(", ") : String(val);
    }
  }
  return out;
}

/** 将 POST /v1/responses 请求体转换为 Chat Completions /v1/chat/completions 请求体 */
export function responsesToChatRequest(reqBody, opts = {}) {
  if (!isObj(reqBody)) throw new BadRequest("Request body must be a JSON object.");
  const {
    defaultModel = "", reasoningMode = "openai_chat", preserveParallelToolCalls = true,
    allowDeveloperRole = false, preserveReasoningContent = true, stripReasoningEffort = false,
    stripToolStrict = false, hasRejectedEffort = null,
    providerId = "", seenReasoning = false, requireReasoningOnTools: forceReasoningTools = false,
    lookupReasoningByCallId = null, forceReasoningEffort = false,
  } = opts;
  const model = typeof reqBody.model === "string" && reqBody.model.trim() ? reqBody.model.trim() : defaultModel;
  if (!model) throw new BadRequest("Missing model.");
  const requireReasoningOnTools = preserveReasoningContent && (forceReasoningTools === true || modelRequiresReasoningOnTools(model, { providerId, seenReasoning }));
  const stream = reqBody.stream !== false;
  const rawMessages = [], customToolNames = new Set(), namespaceMap = new Map(), warnings = [], losses = [];
  if (reqBody.previous_response_id) losses.push({ kind: "unsupported_field", detail: "previous_response_id" });
  if (reqBody.service_tier) losses.push({ kind: "unsupported_field", detail: "service_tier" });
  const rawTools = Array.isArray(reqBody.tools) ? [...reqBody.tools] : [];
  if (typeof reqBody.instructions === "string" && reqBody.instructions.trim()) rawMessages.push({ role: "system", content: reqBody.instructions });
  const inputItems = typeof reqBody.input === "string"
    ? [{ type: "message", role: "user", content: [{ type: "input_text", text: reqBody.input }] }]
    : (Array.isArray(reqBody.input) ? reqBody.input : []);

  let pendingReasoning = "";
  const takePendingReasoning = () => { const r = pendingReasoning; pendingReasoning = ""; return r; };
  const resolveToolReasoning = (callId) => {
    if (!preserveReasoningContent) return "";
    const r = takePendingReasoning();
    return r || (typeof lookupReasoningByCallId === "function" ? String(lookupReasoningByCallId(callId) || "") : "");
  };

  for (const item of inputItems) {
    if (!isObj(item)) continue;
    const type = item.type || (typeof item.role === "string" ? "message" : "");
    if (type === "message") {
      const rawRole = String(item.role || "user");
      const role = rawRole === "developer" ? (allowDeveloperRole ? "developer" : "system") : rawRole;
      if (["system", "developer", "user", "assistant"].includes(role)) {
        const converted = convertContentItems(item.content, warnings, losses);
        if (converted === "" && Array.isArray(item.content) && item.content.length > 0 && role === "user") {
          losses.push({ kind: "empty_projected_message", detail: "user" });
          continue;
        }
        const msg = { role, content: converted };
        if (role === "assistant" && preserveReasoningContent) { const r = takePendingReasoning(); if (r) msg.reasoning_content = r; }
        else if (role === "user") pendingReasoning = "";
        rawMessages.push(msg);
      }
    } else if (type === "agent_message") {
      const msg = { role: "assistant", content: typeof item.text === "string" ? item.text : convertContentItems(item.content, warnings, losses) };
      if (preserveReasoningContent) { const r = takePendingReasoning(); if (r) msg.reasoning_content = r; }
      rawMessages.push(msg);
    } else if (type === "reasoning") {
      if (preserveReasoningContent) {
        const text = [...(item.summary || []), ...(item.content || [])].filter((x) => typeof x?.text === "string").map((x) => x.text).join("\n").trim();
        if (text) pendingReasoning = pendingReasoning ? `${pendingReasoning}\n${text}` : text;
      }
    } else if (type === "function_call") {
      const callId = String(item.call_id || item.id || `call_${crypto.randomUUID().slice(0, 12)}`);
      const args = typeof item.arguments === "string" ? item.arguments : JSON.stringify(item.arguments ?? {});
      appendAssistantToolCall(rawMessages, { id: callId, type: "function", function: { name: qualifyName(item.name, item.namespace), arguments: args } }, resolveToolReasoning(callId), requireReasoningOnTools);
    } else if (type === "function_call_output" || type === "custom_tool_call_output") {
      pendingReasoning = "";
      rawMessages.push({ role: "tool", tool_call_id: String(item.call_id || ""), content: stringifyToolOutput(item.output) });
    } else if (type === "custom_tool_call") {
      const callId = String(item.call_id || item.id || `call_${crypto.randomUUID().slice(0, 12)}`), qName = qualifyName(item.name, item.namespace);
      customToolNames.add(qName);
      appendAssistantToolCall(rawMessages, { id: callId, type: "function", function: { name: qName, arguments: JSON.stringify({ input: String(item.input ?? "") }) } }, resolveToolReasoning(callId), requireReasoningOnTools);
    } else if (type === "additional_tools") {
      if (Array.isArray(item.tools)) rawTools.push(...item.tools);
    } else if (type === "compaction") {
      if (typeof item.summary === "string" && item.summary.trim()) rawMessages.push({ role: "system", content: item.summary.trim() });
    } else if (STRIPPED_ITEMS.has(type)) {
      warnings.push(`Stripped ResponseItem type: ${type}`);
      losses.push({ kind: "stripped_item", detail: String(type) });
    } else {
      warnings.push(`Skipped unknown ResponseItem type: ${String(type)}`);
      losses.push({ kind: "unknown_item", detail: String(type) });
    }
  }
  if (preserveReasoningContent && pendingReasoning) {
    const last = rawMessages[rawMessages.length - 1];
    if (last && last.role === "assistant" && !last.reasoning_content) last.reasoning_content = pendingReasoning;
  }

  const messages = normalizeChatMessages(rawMessages, allowDeveloperRole);
  if (messages.length === 0 && inputItems.length > 0) {
    throw new BadRequest("No representable messages remained after Responses->Chat projection.");
  }
  const tools = convertTools(rawTools, customToolNames, namespaceMap, warnings, { stripToolStrict, losses });
  const body = { model, messages, stream };
  if (tools.length > 0) {
    body.tools = tools;
    if (typeof reqBody.tool_choice === "string") body.tool_choice = reqBody.tool_choice;
    else if (isObj(reqBody.tool_choice) && reqBody.tool_choice.type === "function" && typeof reqBody.tool_choice.name === "string") {
      body.tool_choice = { type: "function", function: { name: reqBody.tool_choice.name } };
    }
    if (preserveParallelToolCalls && typeof reqBody.parallel_tool_calls === "boolean") body.parallel_tool_calls = reqBody.parallel_tool_calls;
  }
  if (!stripReasoningEffort && isObj(reqBody.reasoning) && typeof reqBody.reasoning.effort === "string" && reqBody.reasoning.effort.trim()) {
    const rawEff = reqBody.reasoning.effort.trim().toLowerCase();
    let eff = rawEff;
    if (typeof hasRejectedEffort === "function") {
      let guard = 0;
      while (eff && hasRejectedEffort(eff) && guard++ < 8) eff = stepDownReasoningEffort(eff);
    }
    if (eff !== rawEff) losses.push({ kind: "effort_downgraded_cached", detail: `${rawEff}->${eff || "none"}` });
    if (eff) {
      if (reasoningMode === "openrouter") body.reasoning = { effort: eff };
      else if (reasoningMode !== "strip" && (!DEEPSEEK_NON_REASONING_RE.test(model) || forceReasoningEffort)) body.reasoning_effort = eff;
    }
  }
  if (isObj(reqBody.text) && isObj(reqBody.text.format)) {
    const fmt = reqBody.text.format;
    if (fmt.type === "json_schema" && isObj(fmt.schema)) {
      body.response_format = { type: "json_schema", json_schema: { name: typeof fmt.name === "string" && fmt.name ? fmt.name : "response", schema: fmt.schema, ...(typeof fmt.strict === "boolean" ? { strict: fmt.strict } : {}) } };
    } else if (fmt.type === "json_object") body.response_format = { type: "json_object" };
  }
  if (Number.isInteger(reqBody.max_output_tokens) && reqBody.max_output_tokens > 0) body.max_tokens = reqBody.max_output_tokens;
  if (Number.isFinite(reqBody.temperature)) body.temperature = reqBody.temperature;
  if (Number.isFinite(reqBody.top_p)) body.top_p = reqBody.top_p;
  if (stream) body.stream_options = { include_usage: true };
  return { body, customToolNames, namespaceMap, warnings, losses, stream };
}

/** 严格整型映射 Chat Completions usage → Responses usage（缺省填 0，绝不输出 null 子字段） */
export function mapChatUsage(u) {
  if (!isObj(u)) return null;
  const inputTokens = toNonNegInt(u.prompt_tokens ?? u.input_tokens);
  const outputTokens = toNonNegInt(u.completion_tokens ?? u.output_tokens);
  const totalTokens = Number.isFinite(u.total_tokens) && u.total_tokens >= 0 ? Math.trunc(u.total_tokens) : inputTokens + outputTokens;
  return {
    input_tokens: inputTokens,
    input_tokens_details: { cached_tokens: toNonNegInt(u.prompt_tokens_details?.cached_tokens ?? u.input_tokens_details?.cached_tokens) },
    output_tokens: outputTokens,
    output_tokens_details: { reasoning_tokens: toNonNegInt(u.completion_tokens_details?.reasoning_tokens ?? u.output_tokens_details?.reasoning_tokens) },
    total_tokens: totalTokens,
  };
}
export function formatSseEvent(type, payload) { return `event: ${type}\ndata: ${JSON.stringify({ type, ...payload })}\n\n`; }
function unwrapCustomToolInput(rawArgs) {
  const raw = String(rawArgs ?? "");
  try {
    const parsed = JSON.parse(raw);
    if (typeof parsed === "string") return parsed;
    if (isObj(parsed)) { if (typeof parsed.input === "string") return parsed.input; if (typeof parsed.patch === "string") return parsed.patch; }
  } catch { /* 模型直接输出非 JSON 纯文本 patch 时按原文容错还原 */ }
  return raw;
}

/** 创建 Chat Completions → Responses SSE 增量转译状态机（含硬化内联思考拆分与多形态 tool_calls） */
export function createChatToResponsesTranslator({
  emit, customToolNames = new Set(), namespaceMap = new Map(), model = "",
  providerId = "", onReasoningSeen = null, onToolCallReasoning = null,
  responseId = `resp_${crypto.randomUUID().replace(/-/g, "")}`,
} = {}) {
  let nextOutputIndex = 0, createdSent = false, finished = false, sawReasoning = false, sawMeaningful = false;
  let reasoning = null, message = null, finishReason = null, usage = null, turnReasoning = "";
  const allToolCalls = [], slotToCall = new Map(), callById = new Map(), completedEntries = [];
  const send = (type, payload) => { if (typeof emit === "function") emit(type, payload); };
  const resolveToolMeta = (rawName) => namespaceMap.get(rawName) || { name: rawName, namespace: undefined };
  const doneItem = (outputIndex, item) => { completedEntries.push({ outputIndex, item }); send("response.output_item.done", { output_index: outputIndex, item }); };

  const ensureCreated = () => {
    if (createdSent) return;
    createdSent = true;
    const baseResp = { id: responseId, object: "response", status: "in_progress", ...(model ? { model } : {}), output: [] };
    send("response.created", { response: baseResp });
    send("response.in_progress", { response: baseResp });
  };
  const closeReasoning = () => {
    if (!reasoning || reasoning.closed) return;
    reasoning.closed = true;
    send("response.reasoning_summary_text.done", { item_id: reasoning.itemId, output_index: reasoning.outputIndex, summary_index: 0, text: reasoning.text });
    doneItem(reasoning.outputIndex, { id: reasoning.itemId, type: "reasoning", summary: [{ type: "summary_text", text: reasoning.text }] });
  };
  const closeMessage = () => {
    if (!message || message.closed) return;
    message.closed = true;
    send("response.output_text.done", { item_id: message.itemId, output_index: message.outputIndex, content_index: 0, text: message.text });
    doneItem(message.outputIndex, { id: message.itemId, type: "message", role: "assistant", status: "completed", content: [{ type: "output_text", text: message.text }] });
  };
  const emitReasoningText = (txt) => {
    if (!txt) return;
    sawMeaningful = true;
    if (!sawReasoning) { sawReasoning = true; if (model) rememberModelReasoning(providerId, model); onReasoningSeen?.(); }
    turnReasoning += txt;
    closeMessage();
    if (!reasoning || reasoning.closed) {
      const outputIndex = nextOutputIndex++, itemId = `rs_${outputIndex}`;
      reasoning = { itemId, outputIndex, text: "", closed: false };
      send("response.output_item.added", { output_index: outputIndex, item: { id: itemId, type: "reasoning", summary: [] } });
      send("response.reasoning_summary_part.added", { item_id: itemId, output_index: outputIndex, summary_index: 0, part: { type: "summary_text", text: "" } });
    }
    reasoning.text += txt;
    send("response.reasoning_summary_text.delta", { item_id: reasoning.itemId, output_index: reasoning.outputIndex, summary_index: 0, delta: txt });
  };
  const emitMessageText = (txt) => {
    if (!txt) return;
    sawMeaningful = true;
    closeReasoning();
    if (!message || message.closed) {
      const outputIndex = nextOutputIndex++, itemId = `msg_${outputIndex}`;
      message = { itemId, outputIndex, text: "", closed: false };
      send("response.output_item.added", { output_index: outputIndex, item: { id: itemId, type: "message", role: "assistant", status: "in_progress", content: [] } });
      send("response.content_part.added", { item_id: itemId, output_index: outputIndex, content_index: 0, part: { type: "output_text", text: "", annotations: [] } });
    }
    message.text += txt;
    send("response.output_text.delta", { item_id: message.itemId, output_index: message.outputIndex, content_index: 0, delta: txt });
  };
  const thinkSplitter = createThinkTagSplitter({
    onReasoning: emitReasoningText,
    onText: emitMessageText,
    onCloseReasoning: closeReasoning,
  });

  const onChatChunk = (chunk, isStreaming = true) => {
    if (finished || !isObj(chunk)) return;
    ensureCreated();
    if (isObj(chunk.usage)) usage = chunk.usage;
    const choice = Array.isArray(chunk.choices) ? chunk.choices[0] : null;
    if (!isObj(choice)) return;
    if (typeof choice.finish_reason === "string" && choice.finish_reason) finishReason = choice.finish_reason;
    const delta = isStreaming ? (choice.delta || {}) : (choice.message || {});
    if (!isObj(delta)) return;

    const { reasoning: rDelta, text: cDelta } = extractDeltaParts(delta);
    if (rDelta.length > 0) { thinkSplitter.flush({ dropBlankLead: true }); emitReasoningText(rDelta); }
    if (cDelta.length > 0) thinkSplitter.feed(cDelta);

    if (Array.isArray(delta.tool_calls)) {
      thinkSplitter.reset({ dropBlankLead: true }); closeReasoning(); closeMessage();
      for (const [arrIdx, tc] of delta.tool_calls.entries()) {
        if (!isObj(tc)) continue;
        sawMeaningful = true;
        const tcId = typeof tc.id === "string" && tc.id.trim() ? tc.id.trim() : "";
        const slot = Number.isInteger(tc.index) ? tc.index : arrIdx;
        let st = tcId ? callById.get(tcId) : undefined;
        if (!st) {
          const existing = slotToCall.get(slot);
          if (existing && (!tcId || (!existing.added && existing.syntheticId) || existing.callId === tcId)) {
            st = existing;
            if (tcId && st.syntheticId && !st.added) { st.callId = tcId; st.syntheticId = false; callById.set(tcId, st); }
          } else {
            const outputIndex = nextOutputIndex++;
            const syntheticId = !tcId;
            const callId = tcId || `call_${outputIndex}_${crypto.randomUUID().slice(0, 8)}`;
            st = { itemId: `fc_${outputIndex}`, outputIndex, callId, syntheticId, name: "", isCustom: false, args: "", added: false };
            allToolCalls.push(st);
            if (tcId) callById.set(tcId, st);
          }
        }
        slotToCall.set(slot, st);
        if (typeof tc.function?.name === "string" && tc.function.name && !st.added) {
          if (!(st.name.length >= 2 && tc.function.name === st.name)) st.name += tc.function.name;
          st.isCustom = customToolNames.has(st.name); st.itemId = `${st.isCustom ? "ctc" : "fc"}_${st.outputIndex}`;
        }
        const argChunk = tc.function?.arguments;
        if (typeof argChunk === "string" && argChunk.length > 0) {
          st.args += argChunk;
          if (!st.isCustom && st.name) {
            if (!st.added) {
              st.added = true; const meta = resolveToolMeta(st.name);
              send("response.output_item.added", { output_index: st.outputIndex, item: { id: st.itemId, type: "function_call", status: "in_progress", call_id: st.callId, name: meta.name, ...(meta.namespace ? { namespace: meta.namespace } : {}), arguments: "" } });
              send("response.function_call_arguments.delta", { item_id: st.itemId, output_index: st.outputIndex, call_id: st.callId, delta: st.args });
            } else send("response.function_call_arguments.delta", { item_id: st.itemId, output_index: st.outputIndex, call_id: st.callId, delta: argChunk });
          }
        }
      }
    }
  };

  const finish = () => {
    if (finished) return null;
    finished = true; ensureCreated(); thinkSplitter.flush(); closeReasoning(); closeMessage();
    const isTruncated = finishReason === "length" || finishReason === "content_filter";
    const mappedUsage = mapChatUsage(usage);
    if (isTruncated) {
      // 截断终态（length / content_filter）绝不为尚未完整确认的工具调用发出 completed 可执行项
      const output = completedEntries.sort((a, b) => a.outputIndex - b.outputIndex).map((e) => e.item);
      const resp = { id: responseId, object: "response", status: "incomplete", ...(model ? { model } : {}), output, incomplete_details: { reason: finishReason === "length" ? "max_output_tokens" : "content_filter" }, ...(mappedUsage ? { usage: mappedUsage } : {}) };
      send("response.incomplete", { response: resp }); return resp;
    }
    const sortedCalls = [...allToolCalls].sort((a, b) => a.outputIndex - b.outputIndex);
    if (!sawMeaningful && sortedCalls.length === 0) {
      const resp = { id: responseId, object: "response", status: "failed", ...(model ? { model } : {}), error: { type: "server_error", code: "empty_upstream_stream", message: "Upstream ended without any assistant content, reasoning, or tool calls" } };
      send("response.failed", { response: resp }); return resp;
    }
    // 先校验工具调用完整性（名称非空、非 custom 工具参数为非空合法 JSON 对象），避免畸形/空参数被补成 {} 错发 completed
    for (const st of sortedCalls) {
      const missingName = !String(st.name || "").trim();
      let invalidJsonArgs = false;
      if (!st.isCustom) {
        const trimmedArgs = String(st.args ?? "").trim();
        if (!trimmedArgs) invalidJsonArgs = true;
        else {
          try { if (!isObj(JSON.parse(trimmedArgs))) invalidJsonArgs = true; }
          catch { invalidJsonArgs = true; }
        }
      }
      if (missingName || invalidJsonArgs) {
        const reason = missingName ? "Upstream emitted tool call without a valid function name" : "Upstream emitted empty or non-object JSON tool arguments";
        const resp = { id: responseId, object: "response", status: "failed", ...(model ? { model } : {}), error: { type: "server_error", code: "malformed_tool_call", message: reason } };
        send("response.failed", { response: resp }); return resp;
      }
    }
    for (const st of sortedCalls) {
      if (turnReasoning && typeof onToolCallReasoning === "function") onToolCallReasoning(st.callId, turnReasoning);
      const meta = resolveToolMeta(st.name), nsField = meta.namespace ? { namespace: meta.namespace } : {};
      if (st.isCustom) {
        const rawInput = unwrapCustomToolInput(st.args);
        const item = { id: st.itemId, type: "custom_tool_call", status: "completed", call_id: st.callId, name: meta.name, ...nsField, input: rawInput };
        send("response.output_item.added", { output_index: st.outputIndex, item: { ...item, status: "in_progress", input: "" } });
        send("response.custom_tool_call_input.delta", { item_id: st.itemId, output_index: st.outputIndex, call_id: st.callId, delta: rawInput });
        send("response.custom_tool_call_input.done", { item_id: st.itemId, output_index: st.outputIndex, call_id: st.callId, input: rawInput });
        doneItem(st.outputIndex, item);
      } else {
        const finalArgs = st.args;
        if (!st.added) {
          send("response.output_item.added", { output_index: st.outputIndex, item: { id: st.itemId, type: "function_call", status: "in_progress", call_id: st.callId, name: meta.name, ...nsField, arguments: "" } });
          if (st.args) send("response.function_call_arguments.delta", { item_id: st.itemId, output_index: st.outputIndex, call_id: st.callId, delta: st.args });
        }
        send("response.function_call_arguments.done", { item_id: st.itemId, output_index: st.outputIndex, call_id: st.callId, arguments: finalArgs });
        doneItem(st.outputIndex, { id: st.itemId, type: "function_call", status: "completed", call_id: st.callId, name: meta.name, ...nsField, arguments: finalArgs });
      }
    }
    const output = completedEntries.sort((a, b) => a.outputIndex - b.outputIndex).map((e) => e.item);
    const resp = { id: responseId, object: "response", status: "completed", ...(model ? { model } : {}), output, usage: mappedUsage };
    send("response.completed", { response: resp }); return resp;
  };
  const fail = (code = "upstream_stream_error", msg = "Upstream stream interrupted; please try again in 2s", type = "server_error") => {
    if (finished) return null;
    finished = true; ensureCreated();
    const resp = { id: responseId, object: "response", status: "failed", ...(model ? { model } : {}), error: { type, code, message: msg } };
    send("response.failed", { response: resp }); return resp;
  };
  return {
    onChatChunk, finish, fail,
    getFinishReason: () => finishReason,
    getResponseId: () => responseId,
    sawReasoning: () => sawReasoning,
    hasMeaningfulOutput: () => sawMeaningful || finishReason === "length" || finishReason === "content_filter",
  };
}

/** 非流式 Chat Completions JSON → Responses JSON */
export function chatJsonToResponsesJson(chatJson, opts = {}) {
  const tr = createChatToResponsesTranslator({ ...opts, emit: null });
  if (isObj(chatJson?.error)) {
    return tr.fail(
      resolveUpstreamErrorCode(chatJson.error),
      String(chatJson.error.message || "Upstream error"),
      String(chatJson.error.type || "upstream_error"),
    );
  }
  tr.onChatChunk(chatJson, false);
  return tr.finish();
}

/** 消费上游 Chat Completions SSE（或意外单包 JSON）并驱动 Responses SSE 输出 */
export async function translateChatStreamToResponses(source, opts = {}) {
  const { emit, onChunk, waitFlush = null, customToolNames, namespaceMap, model, providerId = "", onReasoningSeen = null, onToolCallReasoning = null, signal, maxFrameBytes = 2 * 1024 * 1024 } = opts;
  const tr = createChatToResponsesTranslator({ emit, customToolNames, namespaceMap, model, providerId, onReasoningSeen, onToolCallReasoning });
  const decoder = new TextDecoder("utf-8");
  let buffer = "", kind = "", sawDone = false, failedResp = null;
  const exceedsBytes = (str) => str.length * 3 > maxFrameBytes && Buffer.byteLength(str, "utf8") > maxFrameBytes;
  const markFail = (code, msg, type) => {
    const r = tr.fail(code, msg, type);
    if (r) failedResp = r;
    sawDone = true;
    return failedResp;
  };

  const handleData = (data) => {
    const trimmed = data.trim();
    if (!trimmed || KEEPALIVE_DATA_RE.test(trimmed)) return;
    if (trimmed === "[DONE]") { sawDone = true; return; }
    let parsed;
    try { parsed = JSON.parse(trimmed); } catch { /* 上游分片非合法 JSON 时标记流失败 */ markFail("upstream_stream_error", "Upstream returned malformed JSON chunk; please try again in 2s"); return; }
    if (isObj(parsed.error)) {
      markFail(resolveUpstreamErrorCode(parsed.error), String(parsed.error.message || "Upstream stream error"), String(parsed.error.type || "upstream_error"));
      return;
    }
    tr.onChatChunk(parsed, true);
  };
  const drainSse = () => {
    for (;;) {
      const m = /\r?\n\r?\n/.exec(buffer);
      if (!m) break;
      const frame = buffer.slice(0, m.index); buffer = buffer.slice(m.index + m[0].length);
      if (exceedsBytes(frame)) throw new HttpError(502, "Oversized upstream SSE frame", "bad_gateway");
      const lines = frame.split(/\r?\n/), evLine = lines.find((l) => l.startsWith("event:"));
      if (evLine && KEEPALIVE_EVENT_RE.test(evLine.slice(6).trim().toLowerCase())) continue;
      const dataLines = lines.filter((l) => l.startsWith("data:")).map((l) => l.slice(5).replace(/^ /, ""));
      if (dataLines.length) handleData(dataLines.join("\n"));
      if (sawDone) break;
    }
    if (exceedsBytes(buffer)) throw new HttpError(502, "Oversized upstream SSE frame", "bad_gateway");
  };
  try {
    for await (const raw of source) {
      if (signal?.aborted) return null;
      if (typeof onChunk === "function") onChunk();
      buffer += decoder.decode(typeof raw === "string" ? Buffer.from(raw, "utf8") : raw, { stream: true });
      if (!kind) {
        const leading = buffer.trimStart();
        if (leading.startsWith("{")) { kind = "json"; buffer = leading; }
        else if (/^(?:data:|event:|id:|retry:|:)/.test(leading)) { kind = "sse"; buffer = leading; }
      }
      if (kind === "sse") drainSse();
      else if (exceedsBytes(buffer)) throw new HttpError(502, "Oversized upstream JSON response", "bad_gateway");
      if (typeof waitFlush === "function") {
        const ok = await waitFlush();
        if (ok === false || signal?.aborted) return null;
      }
      if (sawDone) break;
    }
    buffer += decoder.decode();
    if (kind === "json") {
      if (exceedsBytes(buffer)) throw new HttpError(502, "Oversized upstream JSON response", "bad_gateway");
      const parsed = JSON.parse(buffer.trim());
      if (isObj(parsed.error)) {
        return markFail(resolveUpstreamErrorCode(parsed.error), String(parsed.error.message || "Upstream error"), String(parsed.error.type || "upstream_error"));
      }
      tr.onChatChunk(parsed, false); return tr.finish();
    }
    if (!sawDone && buffer.trim()) { buffer += "\n\n"; drainSse(); }
    if (failedResp) return failedResp;
    if (!tr.hasMeaningfulOutput()) {
      return markFail("empty_upstream_stream", "Upstream stream ended without any content, tool calls, or finish_reason");
    }
    return (sawDone || tr.getFinishReason() != null) ? tr.finish() : markFail("upstream_stream_error", "Upstream stream interrupted; please try again in 2s");
  } catch (err) {
    if (signal?.aborted) return null;
    const code = err instanceof HttpError && err.code ? err.code : "upstream_stream_error";
    return markFail(code, err?.message ? `Upstream stream interrupted (${err.message}); please try again in 2s` : "Upstream stream interrupted; please try again in 2s");
  }
}

/** 严格判定非流式 Responses JSON 为完整成功终态（拒收空对象、error、failed、incomplete、cancelled） */
export function isCompletedResponsesJson(parsed) {
  if (!isObj(parsed) || parsed.error) return false;
  const st = typeof parsed.status === "string" ? parsed.status.trim().toLowerCase() : "";
  if (st === "failed" || st === "incomplete" || st === "cancelled" || st === "in_progress" || st === "queued") return false;
  if (st === "completed") return true;
  return typeof parsed.id === "string" && parsed.id.trim().length > 0 && Array.isArray(parsed.output) && parsed.output.length > 0;
}

/** 跨 chunk 解析 Responses SSE/单包 JSON 终态，仅在观察到完整成功终态且无失败/截断终态时允许提交负缓存 */
export function createResponsesSseTermTracker(maxBufferBytes = 2 * 1024 * 1024) {
  const decoder = new TextDecoder("utf-8");
  let buf = "", kind = "", sawCompleted = false, sawBad = false;
  const inspectEvent = (ev) => {
    if (!isObj(ev)) return;
    const t = typeof ev.type === "string" ? ev.type.trim().toLowerCase() : "";
    if (t === "response.completed" || t === "response.done") {
      const st = typeof ev.response?.status === "string" ? ev.response.status.trim().toLowerCase() : "";
      if (st === "failed" || st === "incomplete" || st === "cancelled" || isObj(ev.response?.error)) sawBad = true;
      else sawCompleted = true;
    } else if (t === "response.failed" || t === "response.incomplete" || t === "error") {
      sawBad = true;
    }
  };
  const drainFrames = () => {
    for (;;) {
      const m = /\r?\n\r?\n/.exec(buf);
      if (!m) break;
      const frame = buf.slice(0, m.index); buf = buf.slice(m.index + m[0].length);
      const dataLines = frame.split(/\r?\n/).filter((l) => l.startsWith("data:")).map((l) => l.slice(5).replace(/^ /, ""));
      if (!dataLines.length) continue;
      const raw = dataLines.join("\n").trim();
      if (!raw || raw === "[DONE]") continue;
      try { inspectEvent(JSON.parse(raw)); } catch { /* 非 JSON SSE 帧不视为成功终态 */ }
    }
    if (buf.length > maxBufferBytes) { sawBad = true; buf = ""; }
  };
  return {
    push(chunk) {
      if (sawBad) return;
      buf += decoder.decode(typeof chunk === "string" ? Buffer.from(chunk, "utf8") : chunk, { stream: true });
      if (!kind) {
        const lead = buf.trimStart();
        if (lead.startsWith("{")) { kind = "json"; buf = lead; }
        else if (/^(?:data:|event:|id:|retry:|:)/.test(lead)) { kind = "sse"; buf = lead; }
      }
      if (kind === "sse") drainFrames();
      else if (buf.length > maxBufferBytes) { sawBad = true; buf = ""; }
    },
    finish() {
      buf += decoder.decode();
      if (sawBad) return;
      if (kind === "json") {
        try { if (isCompletedResponsesJson(JSON.parse(buf.trim()))) sawCompleted = true; else sawBad = true; }
        catch { /* 损坏 JSON 不可提交负缓存 */ sawBad = true; }
        return;
      }
      if (buf.trim()) { buf += "\n\n"; drainFrames(); }
    },
    canCommit: () => sawCompleted && !sawBad,
  };
}
