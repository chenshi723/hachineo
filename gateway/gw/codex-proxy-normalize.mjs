// ─────────────────────────────────────────────────────────────────────
//  codex-proxy-normalize.mjs —— Responses → Chat 消息/工具归一化与邻接修复（L0 纯模块）
//  严格零内部相对路径 import：负责图片脱敏、内容块转换、工具定义转换与 tool_calls/tool
//  严格邻接修复（后置中途 developer/system、孤立 tool 转 user、缺失 tool_output 补桩）。
// ─────────────────────────────────────────────────────────────────────
const STRIPPED_TOOLS = new Set(["web_search", "web_search_preview", "tool_search", "image_generation", "local_shell", "code_interpreter"]);
const DATA_IMAGE_URI_RE = /^data:(image\/[a-z0-9.+-]+)(?:;[^,]*)?;base64,([A-Za-z0-9+/=\s]+)$/i;
const INLINE_DATA_IMAGE_RE = /data:(image\/[a-z0-9.+-]+)(?:;[^,\s"']*)?;base64,([A-Za-z0-9+/=]{64,})/gi;

const isObj = (v) => v !== null && typeof v === "object" && !Array.isArray(v);
export const qualifyName = (name, ns) => (ns && typeof ns === "string" ? `${ns}__${name}` : String(name || ""));

function base64DecodedBytes(b64Raw) {
  const b64 = String(b64Raw || "").replace(/\s+/g, "");
  return Math.max(0, Math.floor((b64.length * 3) / 4) - (b64.endsWith("==") ? 2 : (b64.endsWith("=") ? 1 : 0)));
}
function describeImagePlaceholder(rawUrl, fallbackMime = "") {
  const s = typeof rawUrl === "string" ? rawUrl.trim() : "", m = DATA_IMAGE_URI_RE.exec(s);
  if (m) return `[image omitted: ${m[1].toLowerCase()}, ${base64DecodedBytes(m[2])} bytes]`;
  if (fallbackMime) return `[image omitted: ${String(fallbackMime).toLowerCase()}]`;
  return (s && s.length <= 200 && /^https?:\/\//i.test(s)) ? `[image omitted: ${s}]` : "[image omitted]";
}
function extractToolImagePlaceholder(part) {
  if (!isObj(part) || (part.type !== "input_image" && part.type !== "image_url" && part.type !== "image")) return null;
  const rawImg = part.image_url ?? part.image ?? part.url;
  const url = typeof rawImg === "string" ? rawImg : (isObj(rawImg) && typeof rawImg.url === "string" ? rawImg.url : "");
  if (url) return describeImagePlaceholder(url, part.mimeType || part.media_type || "");
  if (typeof part.data === "string" && part.data.length > 0) return `[image omitted: ${String(part.mimeType || part.media_type || "image/unknown").toLowerCase()}, ${base64DecodedBytes(part.data)} bytes]`;
  return "[image omitted]";
}
function scrubToolImages(val, depth = 0) {
  if (depth > 8 || val == null) return val;
  if (typeof val === "string") {
    if (DATA_IMAGE_URI_RE.test(val.trim())) return describeImagePlaceholder(val);
    return val.includes("data:image/") ? val.replace(INLINE_DATA_IMAGE_RE, (_m, mime, b64) => `[image omitted: ${mime.toLowerCase()}, ${base64DecodedBytes(b64)} bytes]`) : val;
  }
  if (Array.isArray(val)) return val.map((x) => scrubToolImages(x, depth + 1));
  if (isObj(val)) {
    const imgPh = extractToolImagePlaceholder(val);
    if (imgPh) return imgPh;
    const out = {};
    for (const [k, v] of Object.entries(val)) out[k] = scrubToolImages(v, depth + 1);
    return out;
  }
  return val;
}

export function stringifyToolOutput(output) {
  if (output == null) return "";
  if (typeof output === "string") return scrubToolImages(output);
  if (Array.isArray(output)) {
    const parts = [];
    let allFlat = true;
    for (const p of output) {
      if (typeof p === "string") parts.push(scrubToolImages(p));
      else if (isObj(p) && typeof p.text === "string" && (!p.type || p.type === "input_text" || p.type === "output_text" || p.type === "text")) parts.push(scrubToolImages(p.text));
      else {
        const imgPh = extractToolImagePlaceholder(p);
        if (imgPh) parts.push(imgPh);
        else { allFlat = false; break; }
      }
    }
    if (allFlat) return parts.join("\n");
  }
  const singleImg = extractToolImagePlaceholder(output);
  if (singleImg) return singleImg;
  try { return JSON.stringify(scrubToolImages(output)); } catch { /* 无法序列化时回退字符串 */ return String(output); }
}

export function convertContentItems(content, warnings, losses = null) {
  if (typeof content === "string") return content;
  if (!Array.isArray(content)) return content == null ? "" : String(content);
  const blocks = [];
  const noteLoss = (kind, detail) => {
    if (Array.isArray(losses)) losses.push({ kind, detail });
  };
  for (const part of content) {
    if (typeof part === "string") { if (part) blocks.push({ type: "text", text: part }); continue; }
    if (!isObj(part)) continue;
    const t = part.type;
    if (t === "input_text" || t === "output_text" || t === "text") { if (typeof part.text === "string") blocks.push({ type: "text", text: part.text }); }
    else if (t === "input_image" || t === "image_url") {
      const rawImg = part.image_url ?? part.image, url = typeof rawImg === "string" ? rawImg : (isObj(rawImg) && typeof rawImg.url === "string" ? rawImg.url : "");
      if (!url) { noteLoss("dropped_content", "empty_image_url"); continue; }
      const rawDetail = part.detail ?? (isObj(rawImg) ? rawImg.detail : undefined);
      if (rawDetail === "original") noteLoss("downgraded_detail", "image detail original -> auto");
      blocks.push({ type: "image_url", image_url: { url, detail: !rawDetail || rawDetail === "original" ? "auto" : String(rawDetail) } });
    } else if (t === "input_audio") {
      if (isObj(part.input_audio)) blocks.push({ type: "input_audio", input_audio: part.input_audio });
      else { warnings.push("Stripped unsupported input_audio block"); noteLoss("dropped_content", "input_audio"); }
    } else if (t === "refusal") {
      warnings.push("Skipped refusal content part");
      noteLoss("dropped_content", "refusal");
    } else if (t) {
      warnings.push(`Stripped unsupported content part type: ${String(t)}`);
      noteLoss("dropped_content", String(t));
    }
  }
  if (!blocks.length) return "";
  return blocks.every((b) => b.type === "text") ? blocks.map((b) => b.text).join("") : blocks;
}

export function convertTools(rawTools, customToolNames, namespaceMap, warnings, opts = {}) {
  const out = [], seen = new Set();
  const stripToolStrict = opts?.stripToolStrict === true;
  const losses = Array.isArray(opts?.losses) ? opts.losses : null;
  const push = (t) => { const n = t?.function?.name; if (n && !seen.has(n)) { seen.add(n); out.push(t); } };
  for (const tool of rawTools) {
    if (!isObj(tool)) continue;
    if (tool.type === "function") {
      const fnObj = isObj(tool.function) ? tool.function : tool, name = typeof fnObj.name === "string" ? fnObj.name.trim() : "";
      if (!name) continue;
      const strictVal = typeof fnObj.strict === "boolean" ? fnObj.strict : (typeof tool.strict === "boolean" ? tool.strict : undefined);
      if (stripToolStrict && strictVal !== undefined && losses) losses.push({ kind: "stripped_tool_strict", detail: name });
      push({
        type: "function",
        function: {
          name,
          ...(typeof fnObj.description === "string" ? { description: fnObj.description } : {}),
          parameters: isObj(fnObj.parameters) ? fnObj.parameters : { type: "object", properties: {} },
          ...(!stripToolStrict && strictVal !== undefined ? { strict: strictVal } : {}),
        },
      });
    } else if (tool.type === "custom") {
      const name = typeof tool.name === "string" ? tool.name.trim() : "";
      if (!name) continue;
      customToolNames.add(name);
      const baseDesc = typeof tool.description === "string" ? tool.description.trim() : "";
      const hint = name === "apply_patch" ? "Pass the full patch text starting with '*** Begin Patch' and ending with '*** End Patch' in the `input` field." : "Pass the raw freeform tool input string in the `input` field.";
      push({ type: "function", function: { name, description: baseDesc ? `${baseDesc}\n\n${hint}` : hint, parameters: { type: "object", properties: { input: { type: "string", description: "Raw freeform tool input matching the required grammar." } }, required: ["input"], additionalProperties: false } } });
    } else if (tool.type === "namespace" && typeof tool.name === "string" && Array.isArray(tool.tools)) {
      for (const sub of tool.tools) {
        if (!isObj(sub) || typeof sub.name !== "string") continue;
        const flatName = qualifyName(sub.name, tool.name);
        namespaceMap.set(flatName, { namespace: tool.name, name: sub.name });
        for (const c of convertTools([{ ...sub, name: flatName }], customToolNames, namespaceMap, warnings, opts)) push(c);
      }
    } else {
      const msg = `${STRIPPED_TOOLS.has(tool.type) ? "Stripped unsupported built-in" : "Stripped unknown"} tool type: ${String(tool.type)}`;
      warnings.push(msg);
      if (losses) losses.push({ kind: "stripped_tool", detail: String(tool.type) });
    }
  }
  return out;
}

export function appendAssistantToolCall(messages, toolCall, reasoningText = "", forceReasoningField = false) {
  const last = messages[messages.length - 1];
  if (last && last.role === "assistant") {
    if (!Array.isArray(last.tool_calls)) last.tool_calls = [];
    last.tool_calls.push(toolCall);
    if (reasoningText && !last.reasoning_content) last.reasoning_content = reasoningText;
    else if (forceReasoningField && last.reasoning_content === undefined) last.reasoning_content = "";
  } else {
    const msg = { role: "assistant", content: "", tool_calls: [toolCall] };
    if (reasoningText) msg.reasoning_content = reasoningText;
    else if (forceReasoningField) msg.reasoning_content = "";
    messages.push(msg);
  }
}

function mergeMsgContent(a, b) {
  if (typeof a === "string" && typeof b === "string") return a && b ? `${a}\n\n${b}` : (a || b);
  const toArr = (x) => Array.isArray(x) ? x : (typeof x === "string" && x ? [{ type: "text", text: x }] : []);
  const merged = [...toArr(a), ...toArr(b)];
  return merged.length ? merged : "";
}
function prefixMsgContent(prefix, content) {
  if (typeof content === "string") return content ? `${prefix}${content}` : prefix.trim();
  return Array.isArray(content) ? [{ type: "text", text: prefix }, ...content] : `${prefix}${String(content ?? "")}`;
}
function orphanToolToUser(msg) {
  const text = typeof msg.content === "string" ? msg.content.trim() : stringifyToolOutput(msg.content).trim();
  if (!text) return null;
  const tag = msg.tool_call_id ? `[Tool Output (${msg.tool_call_id})]\n` : "[Tool Output]\n";
  return { role: "user", content: `${tag}${text}` };
}
function stripInternal(msg) {
  if (!msg || !("_midSys" in msg)) return msg;
  const { _midSys: _ignored, ...clean } = msg;
  return clean;
}

/**
 * 归一化消息序列并修复 tool_calls / tool 邻接约束：
 * 1) 合并首部 system/developer，中途 system/developer 折为 [System] user；
 * 2) 若中途 developer/system（或穿插 user）落在 assistant(tool_calls) 与其 tool 响应之间，将其后置到全部匹配 tool 之后；
 * 3) 缺失 tool 响应的 call_id 自动补齐 "(interrupted)" 占位；孤立无主 tool 转为 user 文本（空则丢弃）；
 * 4) 合并相邻 user 与无工具 assistant。
 */
export function normalizeChatMessages(rawMessages, allowDeveloperRole = false) {
  const folded = [];
  let sawNonSystem = false;
  for (const raw of rawMessages) {
    if (raw.role === "system" || raw.role === "developer") {
      if (!sawNonSystem) {
        const leadRole = (allowDeveloperRole && raw.role === "developer") ? "developer" : "system";
        const prev = folded[folded.length - 1];
        if (prev && prev.role === leadRole) prev.content = mergeMsgContent(prev.content, raw.content);
        else folded.push({ role: leadRole, content: raw.content });
        continue;
      }
      folded.push({ role: "user", content: prefixMsgContent("[System]\n", raw.content), _midSys: true });
    } else {
      sawNonSystem = true;
      folded.push({ ...raw });
    }
  }

  const repaired = [];
  for (let i = 0; i < folded.length;) {
    const msg = folded[i];
    if (msg.role === "assistant" && Array.isArray(msg.tool_calls) && msg.tool_calls.length > 0) {
      const expectedIds = [];
      const expectedSet = new Set();
      for (const tc of msg.tool_calls) {
        const cid = String(tc?.id || "");
        if (cid && !expectedSet.has(cid)) { expectedSet.add(cid); expectedIds.push(cid); }
      }
      const matchedTools = [];
      const matchedIds = new Set();
      const deferred = [];
      let j = i + 1;
      const hasPendingAhead = (fromIdx) => {
        for (let k = fromIdx; k < folded.length; k++) {
          const cand = folded[k];
          if (cand.role === "assistant") return false;
          if (cand.role === "tool" && expectedSet.has(cand.tool_call_id) && !matchedIds.has(cand.tool_call_id)) return true;
        }
        return false;
      };
      while (j < folded.length) {
        const next = folded[j];
        if (next.role === "assistant") break;
        if (next.role === "tool") {
          if (expectedSet.has(next.tool_call_id) && !matchedIds.has(next.tool_call_id)) {
            matchedIds.add(next.tool_call_id);
            matchedTools.push(next);
          } else {
            const asUser = orphanToolToUser(next);
            if (asUser) deferred.push(asUser);
          }
          j++;
          continue;
        }
        if (next._midSys || hasPendingAhead(j + 1)) {
          deferred.push(stripInternal(next));
          j++;
          continue;
        }
        break;
      }
      repaired.push(stripInternal(msg));
      for (const t of matchedTools) repaired.push(t);
      for (const cid of expectedIds) {
        if (!matchedIds.has(cid)) repaired.push({ role: "tool", tool_call_id: cid, content: "(interrupted)" });
      }
      for (const d of deferred) repaired.push(d);
      i = j;
      continue;
    }
    if (msg.role === "tool") {
      const asUser = orphanToolToUser(msg);
      if (asUser) repaired.push(asUser);
      i++;
      continue;
    }
    repaired.push(stripInternal(msg));
    i++;
  }

  const out = [];
  for (const msg of repaired) {
    const prev = out[out.length - 1];
    if (prev && prev.role === "user" && msg.role === "user") {
      prev.content = mergeMsgContent(prev.content, msg.content);
    } else if (prev && prev.role === "assistant" && msg.role === "assistant" && !prev.tool_calls?.length) {
      prev.content = mergeMsgContent(prev.content, msg.content);
      if (msg.tool_calls?.length) prev.tool_calls = msg.tool_calls;
      if (msg.reasoning_content) prev.reasoning_content = prev.reasoning_content ? `${prev.reasoning_content}\n${msg.reasoning_content}` : msg.reasoning_content;
      else if (msg.reasoning_content !== undefined && prev.reasoning_content === undefined) prev.reasoning_content = msg.reasoning_content;
    } else {
      out.push(msg);
    }
  }
  return out;
}
