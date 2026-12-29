// ─────────────────────────────────────────────────────────────────────
//  codex-guard-toml.mjs —— 有界零依赖 TOML 顶层键值扫描器（L1，R2-L01）
//  支持基础/字面/多行三引号字符串、\uXXXX/\UXXXXXXXX 转义、续行反斜杠、
//  多行嵌套数组 [...] 与内联表 {...}，准确识别首个真实顶层表头 [section]。
// ─────────────────────────────────────────────────────────────────────

const HEX_RE = /^[0-9A-Fa-f]+$/;
const BARE_KEY_CHAR_RE = /^[A-Za-z0-9_-]$/;
const MAX_SCAN_CHARS = 256 * 1024;
const MAX_NESTING_DEPTH = 64;

function parseUnicodeEscape(src, pos, digits) {
  if (pos + digits > src.length) return null;
  const hex = src.slice(pos, pos + digits);
  if (!HEX_RE.test(hex)) return null;
  const cp = parseInt(hex, 16);
  if (cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff)) return null;
  return { ch: String.fromCodePoint(cp), next: pos + digits };
}

function parseBasicEscape(src, pos, multiline) {
  if (pos >= src.length) return null;
  const ch = src[pos];
  if (multiline && (ch === " " || ch === "\t" || ch === "\r" || ch === "\n")) {
    let i = pos;
    while (i < src.length && (src[i] === " " || src[i] === "\t")) i++;
    if (src[i] === "\r" && src[i + 1] === "\n") i += 2;
    else if (src[i] === "\n") i++;
    else return null;
    while (i < src.length && (src[i] === " " || src[i] === "\t" || src[i] === "\r" || src[i] === "\n")) i++;
    return { ch: "", next: i };
  }
  if (ch === "b") return { ch: "\b", next: pos + 1 };
  if (ch === "t") return { ch: "\t", next: pos + 1 };
  if (ch === "n") return { ch: "\n", next: pos + 1 };
  if (ch === "f") return { ch: "\f", next: pos + 1 };
  if (ch === "r") return { ch: "\r", next: pos + 1 };
  if (ch === '"') return { ch: '"', next: pos + 1 };
  if (ch === "\\") return { ch: "\\", next: pos + 1 };
  if (ch === "u") return parseUnicodeEscape(src, pos + 1, 4);
  if (ch === "U") return parseUnicodeEscape(src, pos + 1, 8);
  return null;
}

function parseBasicString(src, start) {
  let i = start + 1;
  let out = "";
  let valid = true;
  while (i < src.length) {
    const ch = src[i];
    if (ch === '"') return { ok: valid, value: valid ? out : null, next: i + 1 };
    if (ch === "\n" || ch === "\r") return { ok: false, value: null, next: i };
    if (ch === "\\") {
      const esc = parseBasicEscape(src, i + 1, false);
      if (!esc) { valid = false; i += Math.min(2, src.length - i); continue; }
      out += esc.ch;
      i = esc.next;
      continue;
    }
    out += ch;
    i++;
  }
  return { ok: false, value: null, next: i };
}

function parseLiteralString(src, start) {
  let i = start + 1;
  let out = "";
  while (i < src.length) {
    const ch = src[i];
    if (ch === "'") return { ok: true, value: out, next: i + 1 };
    if (ch === "\n" || ch === "\r") return { ok: false, value: null, next: i };
    out += ch;
    i++;
  }
  return { ok: false, value: null, next: i };
}

function parseMultilineBasicString(src, start) {
  let i = start + 3;
  if (src[i] === "\r" && src[i + 1] === "\n") i += 2;
  else if (src[i] === "\n") i++;
  let out = "";
  let valid = true;
  while (i < src.length) {
    const ch = src[i];
    if (ch === '"') {
      let run = 0;
      while (i + run < src.length && src[i + run] === '"') run++;
      if (run >= 3 && run <= 5) {
        out += '"'.repeat(run - 3);
        return { ok: valid, value: valid ? out : null, next: i + run };
      }
      if (run > 5) {
        valid = false;
        return { ok: false, value: null, next: i + run };
      }
      out += '"'.repeat(run);
      i += run;
      continue;
    }
    if (ch === "\\") {
      const esc = parseBasicEscape(src, i + 1, true);
      if (!esc) { valid = false; i += Math.min(2, src.length - i); continue; }
      out += esc.ch;
      i = esc.next;
      continue;
    }
    out += ch;
    i++;
  }
  return { ok: false, value: null, next: i };
}

function parseMultilineLiteralString(src, start) {
  let i = start + 3;
  if (src[i] === "\r" && src[i + 1] === "\n") i += 2;
  else if (src[i] === "\n") i++;
  let out = "";
  while (i < src.length) {
    if (src[i] === "'") {
      let run = 0;
      while (i + run < src.length && src[i + run] === "'") run++;
      if (run >= 3 && run <= 5) {
        out += "'".repeat(run - 3);
        return { ok: true, value: out, next: i + run };
      }
      if (run > 5) return { ok: false, value: null, next: i + run };
      out += "'".repeat(run);
      i += run;
      continue;
    }
    out += src[i];
    i++;
  }
  return { ok: false, value: null, next: i };
}

function skipWsAndComments(src, pos) {
  let i = pos;
  while (i < src.length) {
    const ch = src[i];
    if (ch === " " || ch === "\t" || ch === "\r" || ch === "\n") { i++; continue; }
    if (ch === "#") {
      while (i < src.length && src[i] !== "\n") i++;
      continue;
    }
    break;
  }
  return i;
}

function skipHorizWs(src, pos) {
  let i = pos;
  while (i < src.length && (src[i] === " " || src[i] === "\t")) i++;
  return i;
}

function skipToNextLine(src, pos) {
  let i = pos;
  while (i < src.length && src[i] !== "\n") i++;
  return i < src.length ? i + 1 : i;
}

function parseKeySegment(src, pos) {
  if (pos >= src.length) return null;
  const ch = src[pos];
  if (ch === '"') {
    const r = parseBasicString(src, pos);
    return r.ok ? { key: r.value, next: r.next } : null;
  }
  if (ch === "'") {
    const r = parseLiteralString(src, pos);
    return r.ok ? { key: r.value, next: r.next } : null;
  }
  let i = pos;
  while (i < src.length && BARE_KEY_CHAR_RE.test(src[i])) i++;
  return i > pos ? { key: src.slice(pos, i), next: i } : null;
}

function parseDottedKey(src, pos) {
  const segs = [];
  let i = pos;
  while (i < src.length) {
    const seg = parseKeySegment(src, i);
    if (!seg) return null;
    segs.push(seg.key);
    i = skipHorizWs(src, seg.next);
    if (src[i] === ".") {
      i = skipHorizWs(src, i + 1);
      continue;
    }
    break;
  }
  return { segs, next: i };
}

function skipContainerValue(src, start) {
  const stack = [src[start] === "[" ? "]" : "}"];
  let i = start + 1;
  while (i < src.length && stack.length > 0) {
    const ch = src[i];
    if (ch === "#") {
      while (i < src.length && src[i] !== "\n") i++;
      continue;
    }
    if (src.startsWith('"""', i)) { i = parseMultilineBasicString(src, i).next; continue; }
    if (src.startsWith("'''", i)) { i = parseMultilineLiteralString(src, i).next; continue; }
    if (ch === '"') { i = parseBasicString(src, i).next; continue; }
    if (ch === "'") { i = parseLiteralString(src, i).next; continue; }
    if (ch === "[" || ch === "{") {
      if (stack.length >= MAX_NESTING_DEPTH) return src.length;
      stack.push(ch === "[" ? "]" : "}");
      i++;
      continue;
    }
    if (ch === "]" || ch === "}") {
      if (stack[stack.length - 1] === ch) stack.pop();
      else return skipToNextLine(src, i);
      i++;
      continue;
    }
    i++;
  }
  return i;
}

function parseTomlValue(src, start) {
  if (start >= src.length) return { kind: "other", value: null, next: start };
  let strRes = null;
  if (src.startsWith('"""', start)) strRes = parseMultilineBasicString(src, start);
  else if (src.startsWith("'''", start)) strRes = parseMultilineLiteralString(src, start);
  else if (src[start] === '"') strRes = parseBasicString(src, start);
  else if (src[start] === "'") strRes = parseLiteralString(src, start);
  if (strRes) {
    let end = skipHorizWs(src, strRes.next);
    let cleanEnd = true;
    if (end < src.length && src[end] === "#") {
      end = skipToNextLine(src, end);
    } else if (end < src.length && (src[end] === "\r" || src[end] === "\n")) {
      end = skipToNextLine(src, end);
    } else if (end < src.length) {
      cleanEnd = false;
      end = skipToNextLine(src, end);
    }
    return strRes.ok && cleanEnd
      ? { kind: "string", value: strRes.value, next: end }
      : { kind: "other", value: null, next: end };
  }
  if (src[start] === "[" || src[start] === "{") {
    const after = skipContainerValue(src, start);
    return { kind: "other", value: null, next: skipToNextLine(src, after) };
  }
  return { kind: "other", value: null, next: skipToNextLine(src, start) };
}

/** 扫描 TOML 顶层（首个真实 [section] 表头前）的键值对，供 codex-guard 检测未生效用户顶层配置。 */
export function scanTopLevelTomlAssignments(text) {
  if (typeof text !== "string" || !text) return [];
  const clean = text.startsWith("\uFEFF") ? text.slice(1) : text;
  const src = clean.length > MAX_SCAN_CHARS ? clean.slice(0, MAX_SCAN_CHARS) : clean;
  const entries = [];
  let i = 0;
  while (i < src.length) {
    i = skipWsAndComments(src, i);
    if (i >= src.length) break;
    if (src[i] === "[") break; // 真正的顶层表头（[table] 或 [[array_of_tables]]）
    const parsedKey = parseDottedKey(src, i);
    if (!parsedKey) {
      i = skipToNextLine(src, i);
      continue;
    }
    i = skipHorizWs(src, parsedKey.next);
    if (src[i] !== "=") {
      i = skipToNextLine(src, i);
      continue;
    }
    i = skipHorizWs(src, i + 1);
    const val = parseTomlValue(src, i);
    if (parsedKey.segs.length === 1) {
      entries.push({ key: parsedKey.segs[0], kind: val.kind, value: val.value });
    }
    i = val.next;
  }
  return entries;
}
