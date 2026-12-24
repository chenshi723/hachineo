// ─────────────────────────────────────────────────────────────────────
//  codex-proxy-think.mjs —— 内联思考标签解析与多形态 Delta 分拣（L0 纯模块）
//  严格零内部相对路径 import：供 codex-proxy-codec.mjs 与 codex-events.mjs 共用。
// ─────────────────────────────────────────────────────────────────────
const OPEN_TAGS = ["<think>", "<thinking>", "<thought>"];
const MAX_LEAD_WS = 128;

const isObj = (v) => v !== null && typeof v === "object" && !Array.isArray(v);

function trailingTagPrefix(str, tag) {
  const low = str.toLowerCase();
  const max = Math.min(low.length, tag.length - 1);
  for (let len = max; len >= 1; len--) {
    if (tag.startsWith(low.slice(low.length - len))) return len;
  }
  return 0;
}

function firstNonWsIndex(str) {
  for (let i = 0; i < str.length; i++) {
    const ch = str.charCodeAt(i);
    if (ch !== 32 && ch !== 9 && ch !== 10 && ch !== 13 && ch !== 12 && ch !== 11 && ch !== 0xfeff) return i;
  }
  return str.length;
}

/**
 * 流式内联思考标签拆分器（支持 <think> / <thinking> / <thought> 严格成对匹配）：
 * - 仅在消息起始或前一段思考闭标签紧后（允许空白分隔）进入思考模式；
 * - 一旦输出任意非空白正文（含 Markdown 代码块），永不再把正文中的 <think> 误拆为思考；
 * - 支持在 tool_calls 到来时 reset() 退出未闭合思考态，防止后续文本被吞进思考。
 */
export function createThinkTagSplitter({ onReasoning, onText, onCloseReasoning } = {}) {
  let phase = "lead"; // "lead" | "think" | "prose"
  let buf = "";
  let closeTag = "";
  let trimLeadingNl = false;

  const emitProse = (raw) => {
    const out = trimLeadingNl ? raw.replace(/^[\r\n]+/, "") : raw;
    trimLeadingNl = false;
    if (out) onText?.(out);
  };

  const feed = (rawChunk) => {
    if (typeof rawChunk !== "string" || !rawChunk.length) return;
    if (phase === "prose") {
      onText?.(rawChunk);
      return;
    }
    let s = buf + rawChunk;
    buf = "";
    while (s.length > 0) {
      if (phase === "prose") {
        emitProse(s);
        return;
      }
      if (phase === "lead") {
        const wsEnd = firstNonWsIndex(s);
        if (wsEnd === s.length) {
          if (s.length > MAX_LEAD_WS) {
            phase = "prose";
            emitProse(s);
            return;
          }
          buf = s;
          return;
        }
        const rest = s.slice(wsEnd);
        if (rest[0] !== "<") {
          phase = "prose";
          emitProse(s);
          return;
        }
        const lowRest = rest.toLowerCase();
        const matched = OPEN_TAGS.find((tag) => lowRest.startsWith(tag));
        if (matched) {
          closeTag = `</${matched.slice(1)}`;
          phase = "think";
          trimLeadingNl = false;
          s = rest.slice(matched.length);
          continue;
        }
        if (OPEN_TAGS.some((tag) => tag.startsWith(lowRest))) {
          buf = s;
          return;
        }
        phase = "prose";
        emitProse(s);
        return;
      }
      // phase === "think"
      const idx = s.toLowerCase().indexOf(closeTag);
      if (idx >= 0) {
        const before = s.slice(0, idx);
        if (before) onReasoning?.(before);
        const closeLen = closeTag.length;
        phase = "lead";
        closeTag = "";
        trimLeadingNl = true;
        onCloseReasoning?.();
        s = s.slice(idx + closeLen);
      } else {
        const keep = trailingTagPrefix(s, closeTag);
        const safe = keep ? s.slice(0, s.length - keep) : s;
        if (safe) onReasoning?.(safe);
        buf = keep ? s.slice(s.length - keep) : "";
        return;
      }
    }
  };

  const flush = ({ dropBlankLead = false } = {}) => {
    if (!buf) {
      trimLeadingNl = false;
      return;
    }
    const rem = buf;
    buf = "";
    if (phase === "think") {
      onReasoning?.(rem);
      return;
    }
    if ((dropBlankLead || trimLeadingNl) && !/\S/.test(rem)) {
      trimLeadingNl = false;
      return;
    }
    emitProse(rem);
  };

  const reset = ({ dropBlankLead = false } = {}) => {
    const wasThink = phase === "think";
    flush({ dropBlankLead });
    phase = "lead";
    closeTag = "";
    trimLeadingNl = false;
    if (wasThink) onCloseReasoning?.();
  };

  return { feed, flush, reset };
}

function extractStringField(val, keys) {
  if (typeof val === "string") return val;
  if (Array.isArray(val)) return val.map((x) => extractStringField(x, keys)).join("");
  if (isObj(val)) {
    for (const k of keys) {
      if (typeof val[k] === "string" && val[k]) return val[k];
    }
    if (Array.isArray(val.content)) return extractStringField(val.content, keys);
    if (Array.isArray(val.summary)) return extractStringField(val.summary, keys);
  }
  return "";
}

function extractReasoningDetails(details) {
  if (typeof details === "string") return details;
  if (!Array.isArray(details)) return "";
  let out = "";
  for (const item of details) {
    if (typeof item === "string") {
      out += item;
      continue;
    }
    if (!isObj(item)) continue;
    const t = typeof item.type === "string" ? item.type.toLowerCase() : "";
    if (t === "reasoning.encrypted" || t === "encrypted") continue;
    out += extractStringField(item, ["text", "summary", "thinking", "content"]);
  }
  return out;
}

const CONTENT_REASONING_TYPES = new Set(["thinking", "reasoning", "reasoning_text", "thought"]);
const CONTENT_TEXT_TYPES = new Set(["", "text", "output_text", "input_text"]);

/**
 * 从 Chat Completions delta / message 统一分拣 reasoning 与可见 text：
 * - 支持 reasoning_content / reasoning / thinking（string 或对象）/ OpenRouter reasoning_details；
 * - 支持数组形态 delta.content 中混排的 { type: "thinking"|"reasoning" } 与普通 text 块；
 * - 自动对同包重复字段去重，跳过 reasoning.encrypted 密文块。
 */
export function extractDeltaParts(delta) {
  if (!isObj(delta)) return { reasoning: "", text: "" };
  const fieldReasoning =
    (typeof delta.reasoning_content === "string" && delta.reasoning_content) ||
    extractStringField(delta.reasoning, ["text", "content", "thinking"]) ||
    extractStringField(delta.thinking, ["thinking", "text", "content"]) ||
    extractReasoningDetails(delta.reasoning_details);

  let contentReasoning = "";
  let text = "";
  const content = delta.content;
  if (typeof content === "string") {
    text = content;
  } else if (Array.isArray(content)) {
    for (const item of content) {
      if (typeof item === "string") {
        text += item;
        continue;
      }
      if (!isObj(item)) continue;
      const t = typeof item.type === "string" ? item.type.toLowerCase() : "";
      if (CONTENT_REASONING_TYPES.has(t)) {
        contentReasoning += extractStringField(item, ["thinking", "text", "content"]);
      } else if (CONTENT_TEXT_TYPES.has(t)) {
        if (typeof item.text === "string") text += item.text;
        else if (typeof item.content === "string") text += item.content;
      }
    }
  }

  const reasoning = (fieldReasoning && contentReasoning && fieldReasoning === contentReasoning)
    ? fieldReasoning
    : `${fieldReasoning}${contentReasoning}`;
  return { reasoning, text };
}
