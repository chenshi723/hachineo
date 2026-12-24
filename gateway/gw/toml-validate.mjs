// ─────────────────────────────────────────────────────────────────────
//  toml-validate.mjs —— 严格 TOML v1.0 递归下降语法与表语义校验器（L0）
//
//  设计目标：
//    · 零内部依赖，纯 L0 模块，语义对齐 Rust toml / Python tomllib
//    · 校验全部键/表头/数组表/字符串转义/多行字符串/数值/日期/数组/内联表/行尾多余标记
//    · 检出重复表头（[a] 重复定义）、表与值冲突、点分键重开显式表、数组缺逗号（[1 2]）、非法字面量（???）
// ─────────────────────────────────────────────────────────────────────

const BARE_KEY_RE = /[A-Za-z0-9_-]/;
const HEX_RE = /[0-9A-Fa-f]/;
const INT_DEC_RE = /^[+-]?(?:0|[1-9](?:_?[0-9])*)$/;
const INT_HEX_RE = /^0x[0-9A-Fa-f](?:_?[0-9A-Fa-f])*$/;
const INT_OCT_RE = /^0o[0-7](?:_?[0-7])*$/;
const INT_BIN_RE = /^0b[01](?:_?[01])*$/;
const FLOAT_RE = /^[+-]?(?:(?:0|[1-9](?:_?[0-9])*)(?:\.[0-9](?:_?[0-9])*(?:[eE][+-]?[0-9](?:_?[0-9])*)?|[eE][+-]?[0-9](?:_?[0-9])*)|inf|nan)$/;
const DATE_RE = /^(\d{4})-(\d{2})-(\d{2})$/;
const TIME_RE = /^(\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?$/;
const DATETIME_RE = /^(\d{4})-(\d{2})-(\d{2})[Tt ](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(?:[Zz]|([+-])(\d{2}):(\d{2}))?$/;

function isValidDateParts(y, m, d) {
  if (m < 1 || m > 12 || d < 1) return false;
  const leap = (y % 4 === 0 && y % 100 !== 0) || (y % 400 === 0);
  const maxDays = [31, leap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31][m - 1];
  return d <= maxDays;
}

function isValidTimeParts(h, mi, s) {
  return h >= 0 && h <= 23 && mi >= 0 && mi <= 59 && s >= 0 && s <= 60;
}

function isDisallowedCtrl(code, allowTab = true) {
  if (code === 0x7f) return true;
  if (code < 0x20) return !(allowTab && code === 0x09);
  return false;
}

function makeNode(kind, ownerScope = null) {
  return { kind, ownerScope, children: Object.create(null), items: kind === "aot" ? [] : null };
}

/**
 * 严格校验 TOML v1.0 文档。
 * 返回 `{ ok: true }` 或 `{ ok: false, reason: "invalid_toml", error: "<reason>@L<line>" }`。
 */
export function validateTomlSyntax(raw) {
  const s = String(raw ?? "");
  const len = s.length;
  let pos = 0;
  let line = 1;

  const fail = (code) => ({ ok: false, reason: "invalid_toml", error: `${code}@L${line}` });

  const skipWs = () => {
    while (pos < len && (s[pos] === " " || s[pos] === "\t")) pos++;
  };

  const skipComment = () => {
    if (pos < len && s[pos] === "#") {
      pos++;
      while (pos < len && s[pos] !== "\n" && s[pos] !== "\r") {
        if (isDisallowedCtrl(s.charCodeAt(pos), true)) return fail("invalid_control_char");
        pos++;
      }
    }
    return null;
  };

  const consumeNewline = () => {
    if (pos < len && s[pos] === "\r") {
      if (pos + 1 < len && s[pos + 1] === "\n") { pos += 2; line++; return true; }
      return false;
    }
    if (pos < len && s[pos] === "\n") { pos++; line++; return true; }
    return false;
  };

  const skipWsAndNewlines = () => {
    while (pos < len) {
      skipWs();
      const cerr = skipComment();
      if (cerr) return cerr;
      if (!consumeNewline()) break;
    }
    return null;
  };

  const parseEscape = () => {
    if (pos >= len) return fail("unclosed_string");
    const c = s[pos++];
    if (c === "b" || c === "t" || c === "n" || c === "f" || c === "r" || c === '"' || c === "\\") return { ok: true, ch: c };
    if (c === "u" || c === "U") {
      const n = c === "u" ? 4 : 8;
      if (pos + n > len) return fail("invalid_escape");
      const hex = s.slice(pos, pos + n);
      for (let i = 0; i < n; i++) if (!HEX_RE.test(hex[i])) return fail("invalid_escape");
      const cp = parseInt(hex, 16);
      if (cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff)) return fail("invalid_unicode_scalar");
      pos += n;
      return { ok: true, ch: String.fromCodePoint(cp) };
    }
    return fail("invalid_escape");
  };

  const parseBasicString = () => {
    pos++; // skip opening "
    let out = "";
    while (pos < len) {
      const c = s[pos];
      if (c === '"') { pos++; return { ok: true, value: out }; }
      if (c === "\n" || c === "\r") return fail("unclosed_string");
      if (c === "\\") {
        pos++;
        const e = parseEscape();
        if (!e.ok) return e;
        out += e.ch;
        continue;
      }
      if (isDisallowedCtrl(s.charCodeAt(pos), true)) return fail("invalid_control_char");
      out += c;
      pos++;
    }
    return fail("unclosed_string");
  };

  const parseLiteralString = () => {
    pos++; // skip opening '
    let out = "";
    while (pos < len) {
      const c = s[pos];
      if (c === "'") { pos++; return { ok: true, value: out }; }
      if (c === "\n" || c === "\r") return fail("unclosed_string");
      if (isDisallowedCtrl(s.charCodeAt(pos), true)) return fail("invalid_control_char");
      out += c;
      pos++;
    }
    return fail("unclosed_string");
  };

  const parseMultilineBasicString = () => {
    pos += 3;
    consumeNewline();
    while (pos < len) {
      if (s.startsWith('"""', pos)) {
        let qCount = 0;
        while (pos + qCount < len && s[pos + qCount] === '"') qCount++;
        if (qCount > 5) return fail("invalid_multiline_quotes");
        pos += qCount;
        return { ok: true };
      }
      const c = s[pos];
      if (c === "\\") {
        pos++;
        let wsPos = pos;
        while (wsPos < len && (s[wsPos] === " " || s[wsPos] === "\t")) wsPos++;
        if (wsPos < len && (s[wsPos] === "\n" || (s[wsPos] === "\r" && s[wsPos + 1] === "\n"))) {
          pos = wsPos;
          while (pos < len) {
            if (s[pos] === " " || s[pos] === "\t") { pos++; continue; }
            if (consumeNewline()) continue;
            break;
          }
          continue;
        }
        const e = parseEscape();
        if (!e.ok) return e;
        continue;
      }
      if (consumeNewline()) continue;
      if (isDisallowedCtrl(s.charCodeAt(pos), true)) return fail("invalid_control_char");
      pos++;
    }
    return fail("unclosed_multiline_string");
  };

  const parseMultilineLiteralString = () => {
    pos += 3;
    consumeNewline();
    while (pos < len) {
      if (s.startsWith("'''", pos)) {
        let qCount = 0;
        while (pos + qCount < len && s[pos + qCount] === "'") qCount++;
        if (qCount > 5) return fail("invalid_multiline_quotes");
        pos += qCount;
        return { ok: true };
      }
      if (consumeNewline()) continue;
      if (isDisallowedCtrl(s.charCodeAt(pos), true)) return fail("invalid_control_char");
      pos++;
    }
    return fail("unclosed_multiline_string");
  };

  const parseSimpleKey = () => {
    if (pos >= len) return fail("invalid_key");
    if (s[pos] === '"') {
      if (s.startsWith('"""', pos)) return fail("invalid_key");
      return parseBasicString();
    }
    if (s[pos] === "'") {
      if (s.startsWith("'''", pos)) return fail("invalid_key");
      return parseLiteralString();
    }
    const start = pos;
    while (pos < len && BARE_KEY_RE.test(s[pos])) pos++;
    if (pos === start) return fail("invalid_key");
    return { ok: true, value: s.slice(start, pos) };
  };

  const parseKeyPath = () => {
    const segs = [];
    for (;;) {
      skipWs();
      const k = parseSimpleKey();
      if (!k.ok) return k;
      segs.push(k.value);
      skipWs();
      if (pos < len && s[pos] === ".") { pos++; continue; }
      break;
    }
    return { ok: true, segs };
  };

  const parseScalarAtom = () => {
    const start = pos;
    while (pos < len) {
      const c = s[pos];
      if (c === " " || c === "\t" || c === "\n" || c === "\r" || c === "#" || c === "," || c === "]" || c === "}") break;
      pos++;
    }
    let tok = s.slice(start, pos);
    if (!tok) return fail("missing_value");

    // 处理带空格分隔符的日期时间（YYYY-MM-DD HH:MM:SS...）
    if (DATE_RE.test(tok) && pos < len && s[pos] === " " && pos + 1 < len && /\d/.test(s[pos + 1])) {
      const saved = pos;
      pos++;
      const tStart = pos;
      while (pos < len) {
        const c = s[pos];
        if (c === " " || c === "\t" || c === "\n" || c === "\r" || c === "#" || c === "," || c === "]" || c === "}") break;
        pos++;
      }
      const nextTok = s.slice(tStart, pos);
      if (DATETIME_RE.test(`${tok} ${nextTok}`)) tok = `${tok} ${nextTok}`;
      else pos = saved;
    }

    if (tok === "true" || tok === "false") return { ok: true };
    if (INT_DEC_RE.test(tok) || INT_HEX_RE.test(tok) || INT_OCT_RE.test(tok) || INT_BIN_RE.test(tok) || FLOAT_RE.test(tok)) {
      return { ok: true };
    }
    const dm = DATE_RE.exec(tok);
    if (dm) return isValidDateParts(+dm[1], +dm[2], +dm[3]) ? { ok: true } : fail("invalid_date");
    const tm = TIME_RE.exec(tok);
    if (tm) return isValidTimeParts(+tm[1], +tm[2], +tm[3]) ? { ok: true } : fail("invalid_time");
    const dtm = DATETIME_RE.exec(tok);
    if (dtm) {
      if (!isValidDateParts(+dtm[1], +dtm[2], +dtm[3]) || !isValidTimeParts(+dtm[4], +dtm[5], +dtm[6])) return fail("invalid_datetime");
      if (dtm[8] !== undefined && (+dtm[9] > 23 || +dtm[10] > 59)) return fail("invalid_datetime");
      return { ok: true };
    }
    return fail("invalid_value");
  };

  const defineKeyValue = (scopeNode, segs, valKind, ownerScope) => {
    let cur = scopeNode;
    for (let i = 0; i < segs.length - 1; i++) {
      const seg = segs[i];
      let next = cur.children[seg];
      if (!next) {
        next = makeNode("dotted", ownerScope);
        cur.children[seg] = next;
      } else if (next.kind === "dotted" && next.ownerScope === ownerScope) {
        // 同一作用域内允许通过点分键继续向同一个点分表添加新字段
      } else if (next.kind === "implicit") {
        // 标准子表 [a.b.c] 先隐式建了 a，随后在父表内用 a.x = 1 时，若未显式声明 [a] 允许继续添键并锁为 dotted
        next.kind = "dotted";
        next.ownerScope = ownerScope;
      } else {
        return fail("duplicate_or_conflict_key");
      }
      cur = next;
    }
    const last = segs[segs.length - 1];
    if (Object.prototype.hasOwnProperty.call(cur.children, last)) {
      return fail(`duplicate_key:${segs.join(".")}`);
    }
    cur.children[last] = makeNode(valKind, ownerScope);
    return { ok: true };
  };

  const parseArray = () => {
    pos++; // skip [
    for (;;) {
      const e = skipWsAndNewlines();
      if (e) return e;
      if (pos >= len) return fail("unclosed_bracket");
      if (s[pos] === "]") { pos++; return { ok: true, kind: "value" }; }
      const v = parseValue();
      if (!v.ok) return v;
      const e2 = skipWsAndNewlines();
      if (e2) return e2;
      if (pos >= len) return fail("unclosed_bracket");
      if (s[pos] === ",") { pos++; continue; }
      if (s[pos] === "]") { pos++; return { ok: true, kind: "value" }; }
      return fail("expected_comma_in_array");
    }
  };

  const parseInlineTable = () => {
    pos++; // skip {
    const tbl = makeNode("inline");
    skipWs();
    if (pos < len && s[pos] === "}") { pos++; return { ok: true, kind: "inline" }; }
    for (;;) {
      skipWs();
      if (pos >= len || s[pos] === "\n" || s[pos] === "\r") return fail("unclosed_inline_table");
      const kp = parseKeyPath();
      if (!kp.ok) return kp;
      skipWs();
      if (pos >= len || s[pos] !== "=") return fail("expected_equals_in_inline_table");
      pos++;
      skipWs();
      const v = parseValue();
      if (!v.ok) return v;
      const def = defineKeyValue(tbl, kp.segs, v.kind || "value", tbl);
      if (!def.ok) return def;
      skipWs();
      if (pos >= len || s[pos] === "\n" || s[pos] === "\r") return fail("unclosed_inline_table");
      if (s[pos] === ",") { pos++; continue; }
      if (s[pos] === "}") { pos++; return { ok: true, kind: "inline" }; }
      return fail("expected_comma_in_inline_table");
    }
  };

  const parseValue = () => {
    if (pos >= len) return fail("missing_value");
    if (s.startsWith('"""', pos)) return parseMultilineBasicString();
    if (s.startsWith("'''", pos)) return parseMultilineLiteralString();
    if (s[pos] === '"') return parseBasicString();
    if (s[pos] === "'") return parseLiteralString();
    if (s[pos] === "[") return parseArray();
    if (s[pos] === "{") return parseInlineTable();
    return parseScalarAtom();
  };

  const root = makeNode("explicit");
  let curTable = root;

  const openTableHeader = (segs, isArray) => {
    let cur = root;
    for (let i = 0; i < segs.length - 1; i++) {
      const seg = segs[i];
      let next = cur.children[seg];
      if (!next) {
        next = makeNode("implicit");
        cur.children[seg] = next;
        cur = next;
      } else if (next.kind === "implicit" || next.kind === "explicit") {
        cur = next;
      } else if (next.kind === "aot" && next.items.length > 0) {
        cur = next.items[next.items.length - 1];
      } else {
        return fail("table_header_conflict");
      }
    }
    const last = segs[segs.length - 1];
    const existing = cur.children[last];
    if (isArray) {
      if (!existing) {
        const aot = makeNode("aot");
        const item = makeNode("explicit");
        aot.items.push(item);
        cur.children[last] = aot;
        curTable = item;
        return { ok: true };
      }
      if (existing.kind === "aot") {
        const item = makeNode("explicit");
        existing.items.push(item);
        curTable = item;
        return { ok: true };
      }
      return fail("duplicate_or_conflict_array_table");
    }
    if (!existing) {
      const tbl = makeNode("explicit");
      cur.children[last] = tbl;
      curTable = tbl;
      return { ok: true };
    }
    if (existing.kind === "implicit") {
      existing.kind = "explicit";
      curTable = existing;
      return { ok: true };
    }
    return fail(`duplicate_table:${segs.join(".")}`);
  };

  while (pos < len) {
    const e = skipWsAndNewlines();
    if (e) return e;
    if (pos >= len) break;

    if (s[pos] === "[") {
      const isArray = s[pos + 1] === "[";
      pos += isArray ? 2 : 1;
      const kp = parseKeyPath();
      if (!kp.ok) return kp;
      skipWs();
      if (isArray) {
        if (!s.startsWith("]]", pos)) return fail("invalid_section_header");
        pos += 2;
      } else {
        if (s[pos] !== "]") return fail("invalid_section_header");
        pos += 1;
      }
      skipWs();
      const cerr = skipComment();
      if (cerr) return cerr;
      if (pos < len && !consumeNewline()) return fail("trailing_tokens_after_header");
      const opened = openTableHeader(kp.segs, isArray);
      if (!opened.ok) return opened;
      continue;
    }

    const kp = parseKeyPath();
    if (!kp.ok) return kp;
    skipWs();
    if (pos >= len || s[pos] !== "=") return fail("expected_assignment");
    pos++;
    skipWs();
    const v = parseValue();
    if (!v.ok) return v;
    const def = defineKeyValue(curTable, kp.segs, v.kind || "value", curTable);
    if (!def.ok) return def;
    skipWs();
    const cerr = skipComment();
    if (cerr) return cerr;
    if (pos < len && !consumeNewline()) return fail("trailing_tokens_after_value");
  }

  return { ok: true };
}
