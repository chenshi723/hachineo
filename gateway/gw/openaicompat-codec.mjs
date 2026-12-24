// ─────────────────────────────────────────────────────────────────────
//  openaicompat-codec.mjs —— Gemini ↔ OpenAI Chat Completions 纯协议编解码器
//
//  职责边界（R-83）：
//  · 只负责请求/响应/SSE 事件转换、错误码映射、脱敏与 400 参数降级（纯 L0 叶模块，零网关依赖）；
//  · 不持有 HTTP 服务器、上游连接池、限流器、端点配置或入口代际状态。
// ─────────────────────────────────────────────────────────────────────

export const MAX_RESULT = 8 * 1024 * 1024;     // 非流式上游回复上限
export const MAX_FRAME = 2 * 1024 * 1024;      // 单条 SSE 事件上限
export const MAX_TOOL_ARGS = 1024 * 1024;
export const OPENAI_EFFORTS = ["low", "medium", "high", "xhigh"];
export const EFFORT_SLOTS = ["", ...OPENAI_EFFORTS];

export const ERRORS = {
  400: "INVALID_ARGUMENT", 401: "UNAUTHENTICATED", 402: "RESOURCE_EXHAUSTED", 403: "PERMISSION_DENIED",
  404: "NOT_FOUND", 413: "RESOURCE_EXHAUSTED", 429: "RESOURCE_EXHAUSTED",
  502: "UNAVAILABLE", 503: "UNAVAILABLE", 504: "DEADLINE_EXCEEDED",
};
export const FINISH_REASON_MAP = {
  stop: "STOP",
  length: "MAX_TOKENS",
  tool_calls: "STOP",
  function_call: "STOP",
  end_turn: "STOP",
  stop_sequence: "STOP",
  content_filter: "SAFETY",
};

export class HttpError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}
export class BadRequest extends Error {}
export class BadCompletion extends Error {}

const object = (x) => x !== null && typeof x === "object" && !Array.isArray(x);
const field = (o, camel, snake) => o?.[camel] ?? o?.[snake];
const own = (o, k) => Object.hasOwn(o, k);
const need = (ok, message) => { if (!ok) throw new BadRequest(message); };
const upstreamOk = (ok) => { if (!ok) throw new BadCompletion("Invalid Chat Completions response."); };

export function normalizeEffort(raw) {
  const s = typeof raw === "string" ? raw.trim().toLowerCase() : "";
  return OPENAI_EFFORTS.includes(s) ? s : "";
}

export function formatErrorResponse(err) {
  const status = err instanceof HttpError ? err.status : err instanceof BadRequest ? 400 : err instanceof BadCompletion ? 502 : 502;
  const message = err instanceof HttpError || err instanceof BadRequest || err instanceof BadCompletion
    ? err.message
    : "The local bridge connection failed.";
  return { status, body: { error: { code: status, status: ERRORS[status], message } } };
}

export function redactKey(text, key) {
  let s = String(text == null ? "" : text);
  const k = key == null ? "" : String(key);
  if (k.length >= 8) {
    s = s.split(k).join("…");
    const enc = encodeURIComponent(k);
    if (enc !== k) s = s.split(enc).join("…");
    const encLower = enc.replace(/%[0-9A-F]{2}/g, (m) => m.toLowerCase());
    if (encLower !== enc && encLower !== k) s = s.split(encLower).join("…");
  }
  s = s.replace(/\bBearer\s+[A-Za-z0-9._~+/=-]+/gi, "Bearer …");
  s = s.replace(/\bsk-[A-Za-z0-9_-]{8,}/g, "…");
  return s;
}

function isThoughtSignatureOnly(part) {
  const keys = Object.keys(part);
  if (!keys.length) return false;
  let hasSig = false;
  for (const k of keys) {
    if (k === "thoughtSignature" || k === "thought_signature") {
      if (typeof part[k] !== "string") return false;
      hasSig = true;
    } else {
      return false;
    }
  }
  return hasSig;
}

// ── Gemini 请求 → OpenAI Chat Completions 请求 ─────────────────────────
function schema(value, depth = 0) {
  need(object(value) && depth < 40, "Invalid or overly nested schema.");
  const out = Object.create(null);
  for (const [k, v] of Object.entries(value)) {
    if (k === "properties" || k === "$defs") {
      need(object(v), "Invalid schema properties.");
      out[k] = Object.fromEntries(Object.entries(v).map(([n, s]) => [n, schema(s, depth + 1)]));
    } else if (k === "items" || (k === "additionalProperties" && object(v))) {
      out[k] = schema(v, depth + 1);
    } else if (["anyOf", "oneOf", "allOf", "prefixItems"].includes(k)) {
      need(Array.isArray(v), "Invalid schema alternatives.");
      out[k] = v.map((s) => schema(s, depth + 1));
    } else if (k === "type") {
      const types = ["object", "array", "string", "boolean", "null", "number", "integer"];
      const converted = (Array.isArray(v) ? v : [v]).map((t) => String(t).toLowerCase());
      need(converted.length > 0 && converted.every((t) => types.includes(t)), "Unsupported schema type.");
      out.type = Array.isArray(v) ? converted : converted[0];
    } else if (k === "$ref") {
      need(typeof v === "string" && v.startsWith("#/"), "Only local schema references are supported.");
      out[k] = v;
    } else if (["title", "description", "required", "format", "pattern", "default", "const", "enum",
      "minItems", "maxItems", "minimum", "maximum", "minLength", "maxLength", "minProperties",
      "maxProperties", "additionalProperties", "examples"].includes(k)) {
      out[k] = v;
    }
  }
  if (value.nullable === true && out.type) out.type = [...new Set([].concat(out.type, "null"))];
  return out;
}

const SAFE_MIME_RE = /^[a-z0-9][a-z0-9.+_-]{0,63}\/[a-z0-9][a-z0-9.+_-]{0,63}$/;

function formatMediaSize(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function cleanBase64(data, { allowUrlSafe = false, allowEmpty = false } = {}) {
  if (typeof data !== "string") return null;
  const s = data.replace(/[\r\n\t ]+/g, "");
  if (!s) return allowEmpty ? "" : null;
  const re = allowUrlSafe ? /^(?:[A-Za-z0-9+/_-]+={0,2})$/ : /^(?:[A-Za-z0-9+/]+={0,2})$/;
  if (s.length % 4 === 1 || !re.test(s) || (s.includes("=") && s.length % 4 !== 0)) return null;
  return s;
}

function media(part, { allowImage = true } = {}) {
  const inline = field(part, "inlineData", "inline_data");
  const rawMime = inline ? field(inline, "mimeType", "mime_type") : null;
  const baseMime = typeof rawMime === "string" ? rawMime.split(";")[0].trim().toLowerCase() : "";
  need(object(inline) && baseMime.length > 0 && typeof inline.data === "string", "Invalid inline media part.");
  if (allowImage && /^image\/(png|jpeg|webp|gif)$/.test(baseMime)) {
    const b64 = cleanBase64(inline.data);
    need(b64 !== null, "Invalid inline media part.");
    return { type: "image_url", image_url: { url: `data:${baseMime};base64,${b64}` } };
  }
  const b64 = cleanBase64(inline.data, { allowUrlSafe: true, allowEmpty: true });
  need(b64 !== null, "Invalid inline media part.");
  const pad = b64.endsWith("==") ? 2 : b64.endsWith("=") ? 1 : 0;
  const bytes = b64.length ? Math.max(0, Math.floor((b64.length * 3) / 4) - pad) : 0;
  const safeMime = SAFE_MIME_RE.test(baseMime) ? baseMime : "application/octet-stream";
  return {
    type: "text",
    text: `[Inline media omitted (${safeMime}, ~${formatMediaSize(bytes)}): OpenAI Chat Completions only supports PNG/JPEG/WebP/GIF images; inspect the local file path if needed.]`,
  };
}

function packParts(parts) {
  return parts.every((p) => p.type === "text") ? parts.map((p) => p.text).join("") : parts;
}

export function toMessages(request) {
  const messages = [];
  const system = field(request, "systemInstruction", "system_instruction");
  if (system != null) {
    need(Array.isArray(system.parts) && system.parts.every((p) => typeof p?.text === "string"), "Invalid system instruction.");
    const text = system.parts.map((p) => p.text).join("\n");
    if (text) messages.push({ role: "system", content: text });
  }
  need(Array.isArray(request.contents) && request.contents.length > 0, "Missing contents.");
  let pending = [];
  let deferredToolParts = [];
  let seq = 0;
  const ids = new Set();
  for (const content of request.contents) {
    const role = content?.role ?? "user";
    need(["user", "model", "function"].includes(role) && Array.isArray(content?.parts), "Invalid content role or parts.");
    const parts = [], toolExtraParts = [], calls = [], resultMessages = [];
    // agy 真机把工具结果写成 role:"model" + 纯 functionResponse（偶尔附带纯 thoughtSignature 占位块）：
    // 只有这种形状才当工具结果，带正文/调用的一律仍按 assistant 处理（否则会误报“上一轮工具调用缺结果”）。
    const hasFuncResp = content.parts.some((p) => object(p) && field(p, "functionResponse", "function_response") != null);
    const resultOnly = hasFuncResp && content.parts.every((p) => object(p) && (field(p, "functionResponse", "function_response") != null || isThoughtSignatureOnly(p)));
    const assistant = role === "model" && !resultOnly;
    if (assistant) {
      need(!pending.length, "Previous tool calls are missing results.");
      if (deferredToolParts.length) {
        messages.push({ role: "user", content: packParts(deferredToolParts) });
        deferredToolParts = [];
      }
    }
    for (const p of content.parts) {
      need(object(p), "Invalid content part.");
      const call = field(p, "functionCall", "function_call");
      const result = field(p, "functionResponse", "function_response");
      if (call != null) {
        need(role === "model" && typeof call?.name === "string" && call.name && (call.args == null || object(call.args)), "Invalid function call.");
        const id = call.id ?? `gemini_history_${++seq}`;
        need(typeof id === "string" && id.length > 0 && id.length <= 256 && !ids.has(id), "Invalid or duplicate function call ID.");
        ids.add(id);
        // OpenAI Chat Completions 严格校验 schema 时不接受 Gemini 专有 extra_content 字段，此处仅保留标准结构
        calls.push({ id, type: "function", function: { name: call.name, arguments: JSON.stringify(call.args ?? {}) } });
        pending.push({ id, name: call.name });
      } else if (result != null) {
        need(!assistant && typeof result?.name === "string" && own(result, "response"), "Invalid function response.");
        const at = pending.findIndex((c) => c.name === result.name && (result.id == null || c.id === result.id));
        need(at >= 0, "Function result does not match a pending call.");
        const [{ id }] = pending.splice(at, 1);
        resultMessages.push({ role: "tool", tool_call_id: id, content: JSON.stringify(result.response) });
        for (const part of result.parts ?? []) {
          need(object(part), "Invalid function response part.");
          if (typeof part.text === "string") {
            if (part.text) toolExtraParts.push({ type: "text", text: part.text });
          } else {
            toolExtraParts.push(media(part, { allowImage: true }));
          }
        }
      } else if (p.thought === true) {
        // 历史思考内容不是用户正文
      } else if (typeof p.text === "string") {
        if (p.text) parts.push({ type: "text", text: p.text });
      } else if (field(p, "inlineData", "inline_data") != null) {
        parts.push(media(p, { allowImage: role !== "model" }));
      } else if (isThoughtSignatureOnly(p)) {
        // agy 可能下发仅含 thoughtSignature 的空签名占位块：安全跳过（保留 fileData 返回 400 的既有契约）
      } else {
        need(false, "Unsupported Gemini content part.");
      }
    }
    if (assistant) {
      const text = packParts(parts);
      if (text || calls.length) messages.push({ role: "assistant", content: text || null, ...(calls.length && { tool_calls: calls }) });
    } else {
      messages.push(...resultMessages);
      if (toolExtraParts.length) deferredToolParts.push(...toolExtraParts);
      if (parts.length) {
        if (pending.length) {
          // 多代理异步回报（如 <SYSTEM_MESSAGE>）可能与未收齐的并行 functionResponse 交错到达：
          // 顺延至全部 tool 消息发完后再合并输出，满足 OpenAI Chat Completions 协议顺序。
          if (deferredToolParts.length && deferredToolParts[deferredToolParts.length - 1].type === "text" && parts[0].type === "text") {
            deferredToolParts.push({ type: "text", text: "\n" });
          }
          deferredToolParts.push(...parts);
        } else {
          const needNl = deferredToolParts.length && deferredToolParts[deferredToolParts.length - 1].type === "text" && parts[0].type === "text";
          const combined = deferredToolParts.length
            ? (needNl ? [...deferredToolParts, { type: "text", text: "\n" }, ...parts] : [...deferredToolParts, ...parts])
            : parts;
          deferredToolParts = [];
          messages.push({ role: "user", content: packParts(combined) });
        }
      } else if (!pending.length && deferredToolParts.length) {
        messages.push({ role: "user", content: packParts(deferredToolParts) });
        deferredToolParts = [];
      }
    }
  }
  need(!pending.length, "No usable messages or missing tool results.");
  if (deferredToolParts.length) messages.push({ role: "user", content: packParts(deferredToolParts) });
  need(messages.length > 0, "No usable messages or missing tool results.");
  return messages;
}

export function toOpenAI(request, model, stream, effort = "") {
  need(object(request), "Expected a Gemini request object.");
  const body = { model, messages: toMessages(request), stream };
  const g = field(request, "generationConfig", "generation_config") ?? {};
  need(object(g), "Invalid generation configuration.");
  const count = field(g, "candidateCount", "candidate_count");
  need(count == null || count === 1 || count === 0, "Only one candidate is supported.");
  const max = field(g, "maxOutputTokens", "max_output_tokens");
  if (Number.isInteger(max) && max > 0) body.max_tokens = max;
  if (Number.isFinite(g.temperature)) body.temperature = g.temperature;
  const topP = field(g, "topP", "top_p");
  if (Number.isFinite(topP)) body.top_p = topP;
  const stop = field(g, "stopSequences", "stop_sequences");
  if (Array.isArray(stop) && stop.length) {
    need(stop.length <= 4 && stop.every((s) => typeof s === "string" && s), "Chat Completions supports at most four nonempty stop sequences.");
    body.stop = stop;
  }
  const mime = field(g, "responseMimeType", "response_mime_type");
  if (mime === "application/json") {
    const spec = field(g, "responseJsonSchema", "response_json_schema") ?? field(g, "responseSchema", "response_schema");
    body.response_format = spec == null ? { type: "json_object" } :
      { type: "json_schema", json_schema: { name: "gemini_response", schema: schema(spec) } };
  }
  // 不把 agy 默认给自带 Gemini 模型塞的 thinkingConfig 转发成 reasoning_effort：
  // gpt-4o / deepseek-chat / Ollama 等非推理模型及常见兼容代理收到该字段会直接 HTTP 400。
  // 仅当用户在界面显式选了思考强度（经本机转发层对应的 per-effort 一次性密钥识别）时才透传 reasoning_effort。
  const eff = normalizeEffort(effort);
  if (eff) body.reasoning_effort = eff;

  const declarations = [];
  need(request.tools == null || Array.isArray(request.tools), "Invalid tools.");
  for (const group of request.tools ?? []) {
    need(object(group), "Invalid tools.");
    const fs = field(group, "functionDeclarations", "function_declarations");
    if (fs == null) {
      // 忽略 Gemini 内置工具（如 googleSearch / urlContext），避免把整轮普通对话直接 400 拦死
      continue;
    }
    need(Array.isArray(fs), "Invalid function declarations.");
    declarations.push(...fs);
  }
  if (declarations.length) {
    const names = new Set();
    body.tools = declarations.map((f) => {
      need(typeof f?.name === "string" && /^[A-Za-z0-9_-]{1,64}$/.test(f.name) && !names.has(f.name), "Invalid or duplicate tool name.");
      names.add(f.name);
      const p = field(f, "parametersJsonSchema", "parameters_json_schema") ?? f.parameters;
      return { type: "function", function: { name: f.name, ...(typeof f.description === "string" && { description: f.description }),
        parameters: p == null ? { type: "object", properties: {} } : schema(p) } };
    });
    const tc = field(request, "toolConfig", "tool_config");
    const fc = field(tc, "functionCallingConfig", "function_calling_config") ?? {};
    const mode = fc.mode ?? "AUTO";
    need(["AUTO", "ANY", "NONE", "MODE_UNSPECIFIED"].includes(mode), "Unsupported function calling mode.");
    const allow = field(fc, "allowedFunctionNames", "allowed_function_names");
    if (allow != null) {
      need(Array.isArray(allow) && allow.every((n) => names.has(n)), "Invalid allowed function names.");
      if (allow.length && mode !== "NONE") body.tools = body.tools.filter((t) => allow.includes(t.function.name));
    }
    if (!body.tools.length) {
      delete body.tools;
    } else {
      if (mode === "NONE") body.tool_choice = "none";
      if (mode === "ANY") body.tool_choice = body.tools.length === 1 ?
        { type: "function", function: { name: body.tools[0].function.name } } : "required";
    }
  }
  if (stream) body.stream_options = { include_usage: true };
  return body;
}

/** 从上游 400 报错文本里提取模型允许的最大输出 token 上限（无法确定时返回 null，由调用方省略字段交上游默认） */
export function extractMaxTokenCap(s, currentVal) {
  const patterns = [
    /\[\s*1\s*,\s*(\d{2,7})\s*\]/,
    /(?:<=|less than or equal to|at most|not exceed|cannot exceed|exceeds?(?:\s+the\s+maximum(?:\s+allowed)?)?|(?:cannot|must not)\s+be\s+greater\s+than|up to|maximum(?: allowed)?(?: number of)?(?: output| completion)? tokens?(?: is| of)?|max(?:imum)?(?: value)?(?: is| of)?|limit(?: is| of)?)\s*[:=]?\s*(\d{2,7})\b/,
    /(?:超过|超出|不能超过|最大(?:值|限制)?(?:为|是)?|上限(?:为|是)?)\s*[:：=]?\s*(\d{2,7})\b/,
    /\b\d{2,7}\)?\s*>\s*(\d{2,7})\b/,
    /\bbetween\s+\d+\s+and\s+(\d{2,7})\b/,
  ];
  for (const re of patterns) {
    const m = re.exec(s);
    if (!m) continue;
    const cap = Number(m[1]);
    if (Number.isInteger(cap) && cap >= 64 && cap < currentVal) return cap;
  }
  return null;
}

/** 针对已知 400 参数差异做无损兼容降级（推理模型的 max_completion_tokens / max_tokens 超限 / temperature / top_p、旧代理的 stream_options）；
 *  绝不静默丢弃用户显式请求的 reasoning_effort，免得以为在跑高思考实际已失效。 */
export function fallbackOpenAiBody(body, errSnippet) {
  const s = String(errSnippet || "").toLowerCase();
  let changed = false;
  const next = { ...body };
  let convertedMaxTokens = false;
  if ("max_tokens" in next && /max_completion_tokens/.test(s)) {
    next.max_completion_tokens = next.max_tokens;
    delete next.max_tokens;
    changed = true;
    convertedMaxTokens = true;
  }
  const tokKey = "max_completion_tokens" in next ? "max_completion_tokens" : ("max_tokens" in next ? "max_tokens" : null);
  const mentionsTokField = /\b(?:max_tokens|max_completion_tokens|max_output_tokens)\b/.test(s)
    || /\b(?:completion|output)\s+tokens?\b/.test(s);
  const mentionsLimit = /(?:too large|exceed(?:s|ed)?|above maximum|maximum|at most|must be\s*(?:<=|less than|at most|between)|between\s+\d+\s+and\s+\d+|valid range|range\s*(?:is|of)?\s*\[|cannot be greater|greater than|out of range|<=|less than or equal|reduce the length of the messages or completion|超过|超出|大于|上限|最大|不能超过|范围)/.test(s);
  if (tokKey && !convertedMaxTokens && mentionsTokField && mentionsLimit) {
    const curVal = Number(next[tokKey]);
    const cap = Number.isInteger(curVal) ? extractMaxTokenCap(s, curVal) : null;
    if (cap != null) next[tokKey] = cap;
    else delete next[tokKey];
    changed = true;
  }
  if ("stream_options" in next && /stream_options/.test(s)) {
    delete next.stream_options;
    changed = true;
  }
  if ("temperature" in next && /\btemperature\b/.test(s) && /(?:unsupported|not supported|does not support|only the default|cannot be|must be 1|disallowed|forbidden)/.test(s)) {
    delete next.temperature;
    changed = true;
  }
  if ("top_p" in next && /\btop_p\b/.test(s) && /(?:unsupported|not supported|does not support|only the default|cannot be|must be 1|disallowed|forbidden)/.test(s)) {
    delete next.top_p;
    changed = true;
  }
  return changed ? next : null;
}

// ── OpenAI 回复与 SSE 帧 → Gemini 回复 ─────────────────────────────────
export function usageOf(u) {
  if (!object(u)) return undefined;
  const out = {};
  for (const [key, n] of Object.entries({ promptTokenCount: u.prompt_tokens, candidatesTokenCount: u.completion_tokens,
    totalTokenCount: u.total_tokens, cachedContentTokenCount: u.prompt_tokens_details?.cached_tokens,
    thoughtsTokenCount: u.completion_tokens_details?.reasoning_tokens })) {
    if (Number.isSafeInteger(n) && n >= 0) out[key] = n;
  }
  if (out.thoughtsTokenCount && out.candidatesTokenCount >= out.thoughtsTokenCount) out.candidatesTokenCount -= out.thoughtsTokenCount;
  if (out.totalTokenCount == null && out.promptTokenCount != null && out.candidatesTokenCount != null) {
    out.totalTokenCount = out.promptTokenCount + out.candidatesTokenCount + (out.thoughtsTokenCount ?? 0);
  }
  return Object.keys(out).length ? out : undefined;
}

export function candidate(parts, finishReason, usage) {
  return {
    candidates: [{ index: 0, ...(parts.length ? { content: { role: "model", parts } } : {}), ...(finishReason && { finishReason }) }],
    ...(usage && { usageMetadata: usage }),
  };
}

export function formatSseCandidate(parts, finishReason, usage) {
  return `data: ${JSON.stringify(candidate(parts, finishReason, usage))}\n\n`;
}

export function extractDeltaContent(raw) {
  if (raw == null) return "";
  if (typeof raw === "string") return raw;
  if (Array.isArray(raw)) {
    let text = "";
    for (const item of raw) {
      if (typeof item === "string") text += item;
      else if (object(item) && typeof item.text === "string") text += item.text;
    }
    return text;
  }
  throw new BadCompletion("Invalid Chat Completions response.");
}

export function parseResult(text) {
  try { return JSON.parse(text); } catch { throw new BadCompletion("Invalid completion JSON."); }
}

export function collect(apiKey = "") {
  const tools = new Map();
  let reason, usage, sawContent = false;
  return {
    push(value, streaming) {
      upstreamOk(object(value));
      if (value.error != null) {
        const rawMsg = typeof value.error === "string"
          ? value.error
          : (value.error?.message || value.error?.code || "Upstream returned an error.");
        const clean = redactKey(rawMsg, apiKey).replace(/\s+/g, " ").trim().slice(0, 240) || "Upstream returned an error.";
        throw new BadCompletion(`Upstream error: ${clean}`);
      }
      upstreamOk(Array.isArray(value.choices) && value.choices.length <= 1);
      usage = usageOf(value.usage) ?? usage;
      const c = value.choices[0];
      if (c == null && !value.choices.length) {
        // Azure OpenAI / OpenRouter / NewAPI 会在 SSE 开头或末尾发空 choices 帧（可能不带 usage）
        upstreamOk(streaming);
        return [];
      }
      upstreamOk(object(c) && (c.index == null || c.index === 0));
      const d = streaming ? c.delta : c.message;
      upstreamOk(object(d));
      const parts = [];
      const thought = d.reasoning_content ?? d.reasoning ?? d.thinking?.content;
      if (typeof thought === "string" && thought) { sawContent = true; parts.push({ text: thought, thought: true }); }
      const content = extractDeltaContent(d.content);
      if (content) { sawContent = true; parts.push({ text: content }); }
      if (d.tool_calls != null) {
        upstreamOk(Array.isArray(d.tool_calls));
        for (const [i, t] of d.tool_calls.entries()) {
          const slot = t?.index ?? i;
          upstreamOk(object(t) && Number.isInteger(slot) && slot >= 0 && slot < 256);
          const f = t.function ?? {};
          upstreamOk(object(f));
          const tool = tools.get(slot) ?? { args: "" };
          if (t.id != null) {
            upstreamOk(typeof t.id === "string" && t.id.length <= 256);
            if (t.id) {
              upstreamOk(!tool.id || t.id === tool.id);
              tool.id = t.id;
            }
          }
          upstreamOk(f.name == null || typeof f.name === "string");
          upstreamOk(f.arguments == null || typeof f.arguments === "string");
          if (f.name) tool.name = (tool.name ?? "") + f.name;
          if (f.arguments) tool.args += f.arguments;
          upstreamOk((tool.name?.length ?? 0) <= 64 && tool.args.length <= MAX_TOOL_ARGS);
          tools.set(slot, tool);
        }
      }
      if (c.finish_reason != null && c.finish_reason !== "") {
        upstreamOk(typeof c.finish_reason === "string");
        reason = own(FINISH_REASON_MAP, c.finish_reason) ? FINISH_REASON_MAP[c.finish_reason] : "OTHER";
      }
      return parts;
    },
    finish(seenChunk = false) {
      if (!reason) {
        // 少数代理/本地模型流末尾只发 [DONE] 漏发 finish_reason：只要已收到有效数据就回落 STOP
        upstreamOk(seenChunk || sawContent || tools.size > 0 || usage != null);
        reason = "STOP";
      }
      const entries = [...tools.entries()].sort(([a], [b]) => a - b);
      const seen = new Set();
      for (const [, f] of entries) {
        if (f.id) {
          upstreamOk(!seen.has(f.id));
          seen.add(f.id);
        }
      }
      let synthSeq = 0;
      const parts = entries.map(([slot, f]) => {
        let args;
        try { args = JSON.parse(f.args || "{}"); } catch { throw new BadCompletion("Invalid tool arguments JSON."); }
        let id = f.id;
        if (!id) {
          do { id = `call_${slot}_${++synthSeq}`; } while (seen.has(id));
          seen.add(id);
        }
        upstreamOk(f.name && object(args) && /^[A-Za-z0-9_-]{1,64}$/.test(f.name));
        return { functionCall: { id, name: f.name, args } };
      });
      return { parts, reason, usage };
    },
  };
}

/**
 * 将 OpenAI 上游流（SSE 或单包 JSON）解码为有序的 Gemini 帧或单包回复。
 * - stream=true：逐帧调用 onFrame(parts, finishReason, usage, isFinal)，末尾必发一次带 finishReason 的结束帧；
 * - stream=false：聚合完成后调用 onJson(payload) 并返回该对象；
 * - signal.aborted 时立刻抛出 Error("aborted") 中止解码且不再发后续帧。
 */
export async function translateCompletion(source, { stream = false, signal = null, apiKey = "", onFrame, onJson } = {}) {
  if (signal?.aborted) throw new Error("aborted");
  const state = collect(apiKey);
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let buffer = "", kind, done = false, seen = false;
  const all = [];
  const emit = async (parts) => {
    if (!parts.length) return;
    if (signal?.aborted) throw new Error("aborted");
    if (stream) await onFrame(parts, undefined, undefined, false);
    else all.push(...parts);
  };
  async function consumeSse() {
    for (;;) {
      const end = /\r?\n\r?\n/.exec(buffer);
      if (!end) break;
      if (end.index > MAX_FRAME) throw new BadCompletion("Oversized completion event.");
      const frame = buffer.slice(0, end.index);
      buffer = buffer.slice(end.index + end[0].length);
      const data = frame.split(/\r?\n/).filter((l) => l.startsWith("data:")).map((l) => l.slice(5).replace(/^ /, "")).join("\n");
      if (!data) continue;
      if (data.trim() === "[DONE]") { done = true; break; }
      seen = true;
      await emit(state.push(parseResult(data), true));
    }
    if (buffer.length > MAX_FRAME) throw new BadCompletion("Oversized completion event.");
  }
  let total = 0;
  const iter = typeof source?.iterator === "function"
    ? source.iterator({ destroyOnReturn: false })
    : source;
  for await (const rawChunk of iter) {
    if (signal?.aborted) throw new Error("aborted");
    const chunk = typeof rawChunk === "string" ? Buffer.from(rawChunk, "utf8") : rawChunk;
    total += chunk.byteLength ?? chunk.length;
    if ((!stream || kind === "json") && total > MAX_RESULT) throw new BadCompletion("Oversized completion.");
    buffer += decoder.decode(chunk, { stream: true });
    if (!kind) {
      buffer = buffer.trimStart();
      if (buffer.startsWith("{")) kind = "json";
      else if (/^(?:data:|event:|id:|retry:|:)/.test(buffer)) kind = "sse";
      else if (total > 1024) throw new BadCompletion("Unexpected completion body.");
    }
    if (kind === "sse") await consumeSse();
    if (done) break;
  }
  if (signal?.aborted) throw new Error("aborted");
  if (done && source?.complete && !source.readableEnded && !source.destroyed && typeof source.resume === "function") {
    source.resume();
  }
  if (kind === "json") {
    seen = true;
    await emit(state.push(parseResult(buffer + decoder.decode()), false));
  } else if (!done) {
    buffer += decoder.decode();
    // 兼容尾帧后缺少空行（如直接 `data: [DONE]\n` 结束连接）的上游
    if (buffer.trim()) {
      buffer += "\n\n";
      await consumeSse();
    }
    if (!seen || buffer.trim()) throw new BadCompletion("Incomplete completion stream.");
  }
  if (signal?.aborted) throw new Error("aborted");
  const final = state.finish(seen);
  if (stream) {
    await onFrame(final.parts, final.reason, final.usage, true);
    return null;
  }
  const payload = candidate([...all, ...final.parts], final.reason, final.usage);
  if (onJson) await onJson(payload);
  return payload;
}
