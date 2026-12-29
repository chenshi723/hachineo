// ─────────────────────────────────────────────────────────────────────
//  toml-codec.mjs —— 引号感知无损 TOML 解析与 MCP / Skill 段落编辑（L0）
//
//  设计合同（Stage 4A [22][24][50]）：
//    · 零内部出边（纯 L0），供 engine-catalog / extension-store / ext-cli 共用
//    · 无损编辑：保留非托管键、注释、未知子表（oauth/env_http_headers/tools.*）、
//      显式空 enabled_tools = []、以及含方括号表头（如 [projects.".../app[1]"]）
//    · 无法无损表达的复杂逐工具策略（hasUnsupportedToolsSubtable）一律拒写
//    · 严格文件读取：仅 ENOENT 允许新建，软链/非普通文件/超限/IO 错一律拒写
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { validateTomlSyntax } from "./toml-validate.mjs";
export { validateTomlSyntax };

export const tomlStr = (s) => JSON.stringify(String(s ?? ""));
export const tomlKey = (k) => (/^[A-Za-z0-9_-]+$/.test(String(k || "")) ? String(k) : JSON.stringify(String(k ?? "")));
export const fmtTomlVal = (v) => (
  typeof v === "boolean" ? (v ? "true" : "false")
    : (typeof v === "number" && Number.isFinite(v) ? String(v)
      : (Array.isArray(v) ? `[${v.map(tomlStr).join(", ")}]` : tomlStr(v)))
);

export const sha256Text = (s) => crypto.createHash("sha256").update(String(s ?? ""), "utf8").digest("hex");

/** 严格读取 TOML 文件并计算内容修订哈希：仅 ENOENT 允许新建，软链/超限/不可读一律拒写 */
export function readTomlStrict(file, maxBytes = 1 << 20) {
  try {
    const st = fs.lstatSync(file);
    if (st.isSymbolicLink()) return { ok: false, exists: true, reason: "symlink_refused", text: "", revision: "" };
    if (!st.isFile()) return { ok: false, exists: true, reason: "not_regular_file", text: "", revision: "" };
    if (st.size > maxBytes) return { ok: false, exists: true, reason: "oversized", text: "", revision: "" };
    const text = fs.readFileSync(file, "utf8");
    return { ok: true, exists: true, reason: "", text, revision: sha256Text(text), size: st.size, mtimeMs: st.mtimeMs };
  } catch (err) {
    if (err?.code === "ENOENT") return { ok: true, exists: false, reason: "", text: "", revision: sha256Text("") };
    return { ok: false, exists: false, reason: err?.code || "read_error", text: "", revision: "" };
  }
}

/** 扫描单行未加引号字符（自动跳过 "..." 转义与 '...' 字面量）；回调返回非 undefined 时立即终止并返回该值 */
function walkUnquoted(line, fn) {
  const s = String(line ?? "");
  let q = null;
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (q === '"') { if (c === "\\" && i + 1 < s.length) i++; else if (c === '"') q = null; continue; }
    if (q === "'") { if (c === "'") q = null; continue; }
    if (c === '"' || c === "'") { q = c; continue; }
    const r = fn(c, i, s);
    if (r !== undefined) return r;
  }
  return undefined;
}

/** 去除 TOML 行尾未加引号的 # 注释（保留双引号转义与单引号字面量内的 #） */
export function stripTomlComment(line) {
  const s = String(line ?? "");
  const cut = walkUnquoted(s, (c, i) => (c === "#" ? i : undefined));
  return (cut === undefined ? s : s.slice(0, cut)).trimEnd();
}

/** 引号感知计算行内未加引号的 [/{ 与 ]/} 括号深度净变化 */
export function countTomlBracketDelta(line) {
  let d = 0;
  walkUnquoted(stripTomlComment(line), (c) => { if (c === "[" || c === "{") d++; else if (c === "]" || c === "}") d--; });
  return d;
}

/** 引号感知匹配 TOML 表头 [section] / [[array.section]]（兼容 [projects."/data/.../app[1]"]） */
export function matchTomlSectionHeader(line) {
  const s = stripTomlComment(line).trim();
  if (!s.startsWith("[") || !s.endsWith("]")) return null;
  const array = s.startsWith("[[") && s.endsWith("]]");
  const inner = (array ? s.slice(2, -2) : s.slice(1, -1)).trim();
  if (!inner) return null;
  let q = null;
  for (let i = 0; i < inner.length; i++) {
    const c = inner[i];
    if (q === '"') { if (c === "\\" && i + 1 < inner.length) i++; else if (c === '"') q = null; continue; }
    if (q === "'") { if (c === "'") q = null; continue; }
    if (c === '"' || c === "'") { q = c; continue; }
    if (c === "[" || c === "]" || c === "," || c === "=") return null;
  }
  return q ? null : { array, header: inner };
}

/** 解析 mcp_servers.<name>[.<sub...>] 表头 */
export function parseMcpSectionHeader(hdr) {
  const m = /^mcp_servers\.(?:"((?:\\.|[^"\\])*)"|'([^']*)'|([A-Za-z0-9_-]+))(?:\.(.+))?$/.exec(String(hdr || "").trim());
  if (!m) return null;
  let name = m[2] ?? m[3] ?? "";
  if (m[1] != null) { try { name = JSON.parse(`"${m[1]}"`); } catch { /* 非法转义按原文 */ name = m[1]; } }
  return { name, sub: m[4] ? m[4].trim() : "" };
}

/** 解析 TOML 键路径（支持裸键、双引号键、单引号键及点分键），非法返回 null */
function parseTomlKeySegments(lhs) {
  const s = String(lhs ?? "").trim();
  if (!s) return null;
  const segs = [];
  for (let i = 0; i < s.length;) {
    while (i < s.length && (s[i] === " " || s[i] === "\t")) i++;
    if (i >= s.length) return null;
    if (s[i] === '"') {
      let j = i + 1, esc = false;
      while (j < s.length && (esc || s[j] !== '"')) { esc = !esc && s[j] === "\\"; j++; }
      if (j >= s.length) return null;
      try { segs.push(JSON.parse(s.slice(i, j + 1))); } catch { return null; }
      i = j + 1;
    } else if (s[i] === "'") {
      const j = s.indexOf("'", i + 1);
      if (j < 0) return null;
      segs.push(s.slice(i + 1, j));
      i = j + 1;
    } else {
      let j = i;
      while (j < s.length && /[A-Za-z0-9_-]/.test(s[j])) j++;
      if (j === i) return null;
      segs.push(s.slice(i, j));
      i = j;
    }
    while (i < s.length && (s[i] === " " || s[i] === "\t")) i++;
    if (i < s.length) { if (s[i] !== "." || ++i >= s.length) return null; }
  }
  return segs.length ? segs : null;
}

/** 定位行内首个位于引号外的 '=' 索引（无则返回 -1） */
function findUnquotedEquals(line) {
  const idx = walkUnquoted(line, (c, i) => (c === "#" ? -1 : (c === "=" ? i : undefined)));
  return idx === undefined ? -1 : idx;
}

/** 提取行首单段键名（统一兼容 bare / "quoted" / 'quoted'），非单段赋值返回 "" */
function extractSingleKeyName(line) {
  const eq = findUnquotedEquals(line);
  if (eq <= 0) return "";
  const segs = parseTomlKeySegments(String(line).slice(0, eq));
  return segs && segs.length === 1 ? segs[0] : "";
}

/** 扫描 TOML 值片段，更新多行字符串状态（"""/'''）与括号栈（[]/{}）并检出未闭合引号/失配括号 */
function scanTomlValueState(text, state) {
  const s = String(text ?? "");
  for (let i = 0; i < s.length;) {
    if (state.inTriple) {
      const t = state.inTriple;
      if (t === '"""' && s[i] === "\\" && i + 1 < s.length) { i += 2; continue; }
      if (s.startsWith(t, i)) {
        const q = t[0];
        let extra = 0;
        while (extra < 2 && s[i + 3 + extra] === q) extra++;
        state.inTriple = null;
        i += 3 + extra;
        continue;
      }
      i++; continue;
    }
    const c = s[i];
    if (c === "#") break;
    if (s.startsWith('"""', i) || s.startsWith("'''", i)) { state.inTriple = s.slice(i, i + 3); i += 3; continue; }
    if (c === '"') {
      let j = i + 1, esc = false;
      while (j < s.length && (esc || s[j] !== '"')) { esc = !esc && s[j] === "\\"; j++; }
      if (j >= s.length) return { ok: false, error: "unclosed_string" };
      i = j + 1; continue;
    }
    if (c === "'") {
      const j = s.indexOf("'", i + 1);
      if (j < 0) return { ok: false, error: "unclosed_string" };
      i = j + 1; continue;
    }
    if (c === "[" || c === "{") state.stack.push(c);
    else if (c === "]" || c === "}") {
      const top = state.stack.pop();
      if ((c === "]" && top !== "[") || (c === "}" && top !== "{")) return { ok: false, error: "unmatched_bracket" };
    }
    i++;
  }
  return { ok: true };
}

/** 引号与多行字符串/括号感知切分 TOML 段落 */
export function splitTomlSections(raw) {
  const secs = [{ header: "", lines: [] }], state = { inTriple: null, stack: [] };
  for (const line of String(raw || "").replace(/\r\n/g, "\n").split("\n")) {
    const insideValue = state.inTriple !== null || state.stack.length > 0;
    const sec = !insideValue ? matchTomlSectionHeader(line) : null;
    if (sec) { secs.push({ header: sec.array ? `[${sec.header}]` : sec.header, lines: [line] }); continue; }
    if (insideValue) scanTomlValueState(line, state);
    else { const eq = findUnquotedEquals(line); if (eq > 0) scanTomlValueState(line.slice(eq + 1), state); }
    secs[secs.length - 1].lines.push(line);
  }
  return secs;
}

/** 剥离由表单托管的基础 MCP 键（含引号键与多行字符串/数组/内联表），保留注释与扩展字段 */
export function stripManagedTomlLines(lines, extraKeys = []) {
  const keySet = new Set(["command", "args", "url", "enabled", "env", "http_headers", "headers", ...extraKeys.filter(Boolean)]);
  const out = [], state = { inTriple: null, stack: [] };
  let dropping = false;
  for (const l of lines) {
    if (state.inTriple !== null || state.stack.length > 0) {
      scanTomlValueState(l, state);
      if (!dropping) out.push(l);
      if (state.inTriple === null && state.stack.length === 0) dropping = false;
      continue;
    }
    const eq = findUnquotedEquals(l), key = eq > 0 ? extractSingleKeyName(l) : "";
    if (eq > 0) scanTomlValueState(l.slice(eq + 1), state);
    if (key && keySet.has(key)) { dropping = state.inTriple !== null || state.stack.length > 0; continue; }
    out.push(l);
  }
  while (out.length && !out[out.length - 1].trim()) out.pop();
  return out;
}

export function parseTomlStr(raw) {
  const s = stripTomlComment(raw).trim();
  if (s.startsWith('"') && s.endsWith('"')) { try { return JSON.parse(s); } catch { /* 非法转义按原文 */ return s.slice(1, -1); } }
  return s.startsWith("'") && s.endsWith("'") ? s.slice(1, -1) : s;
}

function parseTomlStrArray(raw) {
  const s = stripTomlComment(raw).trim();
  if (!s.startsWith("[") || !s.endsWith("]")) return [];
  try { const arr = JSON.parse(s); if (Array.isArray(arr)) return arr.map((x) => String(x)); } catch { /* 非标准 JSON 数组按单项提取 */ }
  const out = [];
  for (const m of s.slice(1, -1).matchAll(/"((?:\\.|[^"\\])*)"|'([^']*)'/g)) out.push(m[1] !== undefined ? parseTomlStr(`"${m[1]}"`) : m[2]);
  return out;
}

function parseTomlScalar(raw) {
  const s = stripTomlComment(raw).trim();
  if (s === "true" || s === "false") return s === "true";
  return /^-?\d+(?:\.\d+)?$/.test(s) ? Number(s) : (s.startsWith("[") && s.endsWith("]") ? parseTomlStrArray(s) : parseTomlStr(s));
}

function parseTomlInlineMap(raw, typed = false) {
  const s = stripTomlComment(raw).trim(), out = {};
  if (!s.startsWith("{") || !s.endsWith("}")) return out;
  for (const m of s.slice(1, -1).matchAll(/(?:"((?:\\.|[^"\\])*)"|'([^']*)'|([A-Za-z0-9_.-]+))\s*=\s*(\[[^\]]*\]|"(?:\\.|[^"\\])*"|'[^']*'|[^,}\s]+)/g)) {
    const k = m[1] != null ? parseTomlStr(`"${m[1]}"`) : (m[2] ?? m[3]);
    if (k) out[k] = typed ? parseTomlScalar(m[4]) : parseTomlStr(m[4]);
  }
  return out;
}

/** 解析 ~/.codex/config.toml 中的全部 [mcp_servers.<name>] 段落及子表 */
export function parseCodexMcpFromToml(raw) {
  const map = new Map(), text = String(raw || "");
  if (!text.trim()) return [];
  let cur = null, curSub = "", pending = null;
  const ensure = (name) => {
    let e = map.get(name);
    if (!e) {
      e = { name, status: "configured", enabled: true, required: false, command: "", args: [], url: "", cwd: "", bearerTokenEnvVar: "", defaultToolsApprovalMode: "", envVars: [], enabledTools: null, disabledTools: null, startupTimeoutSec: null, toolTimeoutSec: null, env: {}, headers: {}, envHttpHeaders: {}, oauth: {}, tools: {}, hasUnsupportedToolsSubtable: false };
      map.set(name, e);
    }
    return e;
  };
  const parseToolsSub = (sub) => {
    const m = /^tools\.(?:"((?:\\.|[^"\\])*)"|'([^']*)'|([A-Za-z0-9_-]+))$/.exec(sub);
    return m ? (m[1] != null ? parseTomlStr(`"${m[1]}"`) : (m[2] ?? m[3])) : null;
  };
  const applyKv = (k, rawV) => {
    if (!cur) return;
    const v = rawV.trim();
    if (curSub === "env") { cur.env[k] = parseTomlStr(v); return; }
    if (curSub === "http_headers" || curSub === "headers") { cur.headers[k] = parseTomlStr(v); return; }
    if (curSub === "env_http_headers") { cur.envHttpHeaders[k] = parseTomlStr(v); return; }
    if (curSub === "oauth") { cur.oauth[k] = parseTomlScalar(v); return; }
    if (curSub === "tools" || curSub.startsWith("tools.")) {
      const tn = parseToolsSub(curSub);
      if (!tn || (v.startsWith("{") && v.endsWith("}"))) { cur.hasUnsupportedToolsSubtable = true; return; }
      (cur.tools[tn] ||= {})[k] = parseTomlScalar(v); return;
    }
    if (curSub) return;
    const strMap = { command: "command", url: "url", cwd: "cwd", bearer_token_env_var: "bearerTokenEnvVar", default_tools_approval_mode: "defaultToolsApprovalMode" };
    const arrMap = { args: "args", env_vars: "envVars", enabled_tools: "enabledTools", disabled_tools: "disabledTools" };
    if (k === "enabled") cur.enabled = v !== "false";
    else if (k === "required") cur.required = v === "true";
    else if (strMap[k]) cur[strMap[k]] = parseTomlStr(v);
    else if (arrMap[k]) cur[arrMap[k]] = parseTomlStrArray(v);
    else if (k === "startup_timeout_sec" || k === "tool_timeout_sec") { const n = Number(v); if (Number.isFinite(n) && n > 0) cur[k === "startup_timeout_sec" ? "startupTimeoutSec" : "toolTimeoutSec"] = n; }
    else if (k === "env") cur.env = { ...cur.env, ...parseTomlInlineMap(v) };
    else if (k === "http_headers" || k === "headers") cur.headers = { ...cur.headers, ...parseTomlInlineMap(v) };
    else if (k === "env_http_headers") cur.envHttpHeaders = { ...cur.envHttpHeaders, ...parseTomlInlineMap(v) };
    else if (k === "oauth") cur.oauth = { ...cur.oauth, ...parseTomlInlineMap(v, true) };
    else if (k === "tools" || k.startsWith("tools.")) cur.hasUnsupportedToolsSubtable = true;
  };
  const flushPending = () => { if (pending) { applyKv(pending.k, pending.v); pending = null; } };
  const switchSec = (sec) => {
    const parsed = !sec.array ? parseMcpSectionHeader(sec.header) : null;
    if (parsed) { cur = ensure(parsed.name); curSub = parsed.sub; if ((curSub === "tools" || curSub.startsWith("tools.")) && !parseToolsSub(curSub)) cur.hasUnsupportedToolsSubtable = true; }
    else { cur = null; curSub = ""; }
  };
  const scanState = { inTriple: null, stack: [] };
  for (const rawLine of text.split(/\r?\n/)) {
    if (pending) {
      const wasTriple = scanState.inTriple !== null;
      const piece = wasTriple ? rawLine : stripTomlComment(rawLine).trim();
      if (piece) pending.v += (wasTriple ? "\n" : " ") + piece;
      scanTomlValueState(rawLine, scanState);
      if (scanState.inTriple === null && scanState.stack.length === 0) flushPending();
      continue;
    }
    if (scanState.inTriple !== null || scanState.stack.length > 0) { scanTomlValueState(rawLine, scanState); continue; }
    const line = stripTomlComment(rawLine).trim();
    if (!line) continue;
    const sec = matchTomlSectionHeader(line);
    if (sec) { switchSec(sec); continue; }
    const eqPos = findUnquotedEquals(rawLine);
    if (eqPos <= 0) continue;
    const rhsRaw = rawLine.slice(eqPos + 1);
    scanTomlValueState(rhsRaw, scanState);
    if (!cur) continue;
    const lhs = rawLine.slice(0, eqPos).trim();
    if (lhs && ((!curSub && /^(?:"tools"|'tools'|tools)\s*\./.test(lhs)) || ((curSub === "tools" || curSub.startsWith("tools.")) && lhs.includes(".")))) { cur.hasUnsupportedToolsSubtable = true; continue; }
    const segs = parseTomlKeySegments(lhs);
    if (!segs || segs.length !== 1) continue;
    const k = segs[0], v = stripTomlComment(rhsRaw).trim();
    if (scanState.inTriple !== null || scanState.stack.length > 0) pending = { k, v }; else applyKv(k, v);
  }
  flushPending();
  return [...map.values()].map((e) => ({ ...e, status: e.enabled && !e.hasUnsupportedToolsSubtable ? "configured" : "disabled" }));
}

function serializeTomlSections(secs) {
  const outLines = [];
  for (const s of secs) {
    const ls = [...s.lines];
    while (ls.length && !ls[ls.length - 1].trim()) ls.pop();
    if (!ls.length) continue;
    if (outLines.length) outLines.push("");
    outLines.push(...ls);
  }
  return outLines.length ? outLines.join("\n") + "\n" : "";
}

/**
 * 纯函数无损编辑 Codex config.toml 中的 MCP 段落（统一支持 add / edit / rename / disable / enable / remove）。
 * 保留所有注释、未知扩展键、未知子表、显式空 enabled_tools = [] 与含方括号表头；遇复杂逐工具策略拒写。
 */
export function editCodexMcpTomlText(raw, op, spec = {}, { rejectDuplicate = false } = {}) {
  const name = String(spec?.name || "").trim();
  const oldName = String(spec?.oldName || name).trim();
  if (!name) return { ok: false, reason: "invalid_name", message: "missing name" };
  const validIn = validateTomlSyntax(raw);
  if (!validIn.ok) return { ok: false, reason: "invalid_toml", message: `invalid config.toml: ${validIn.error}` };

  const parsedAll = parseCodexMcpFromToml(raw);
  const secs = splitTomlSections(raw);
  const matchOf = (s, target) => {
    if (s.header.startsWith("[")) return null;
    const h = parseMcpSectionHeader(s.header);
    return h && h.name === target ? h : null;
  };

  if (op === "disable" || op === "enable") {
    const existing = parsedAll.find((s) => s.name === name);
    if (existing?.hasUnsupportedToolsSubtable) return { ok: false, reason: "unsupported_tools_subtable", message: "unsupported mcp tools subtable" };
    const main = secs.find((s) => { const h = matchOf(s, name); return h && !h.sub; });
    if (!main) {
      if (op === "disable" && secs.some((s) => !!matchOf(s, name))) secs.splice(0, secs.length, ...secs.filter((s) => !matchOf(s, name)));
      else return { ok: false, reason: "not_found", message: `MCP server not found: ${name}` };
    } else {
      const want = `enabled = ${op === "enable" ? "true" : "false"}`, st = { inTriple: null, stack: [] };
      let idx = -1;
      for (let i = 1; i < main.lines.length; i++) {
        const l = main.lines[i];
        if (st.inTriple !== null || st.stack.length > 0) { scanTomlValueState(l, st); continue; }
        if (extractSingleKeyName(l) === "enabled") { idx = i; break; }
        const eq = findUnquotedEquals(l);
        if (eq > 0) scanTomlValueState(l.slice(eq + 1), st);
      }
      if (idx > 0) main.lines[idx] = want; else main.lines.splice(1, 0, want);
    }
    return { ok: true, changed: true, removed: false, text: serializeTomlSections(secs) };
  }

  if (op === "remove") {
    const kept = secs.filter((s) => !matchOf(s, name));
    return kept.length === secs.length
      ? { ok: true, changed: false, removed: false, text: String(raw || "") }
      : { ok: true, changed: true, removed: true, text: serializeTomlSections(kept) };
  }

  if (op === "add" || op === "edit") {
    const srcName = op === "edit" ? oldName : name;
    const oldEntry = parsedAll.find((s) => s.name === srcName) || null;
    if (oldEntry?.hasUnsupportedToolsSubtable || spec?.hasUnsupportedToolsSubtable) {
      return { ok: false, reason: "unsupported_tools_subtable", message: "unsupported mcp tools subtable" };
    }
    const oldMain = secs.find((s) => { const h = matchOf(s, srcName); return h && !h.sub; });
    const oldSubs = secs.filter((s) => { const h = matchOf(s, srcName); return h && !!h.sub; });
    if (op === "add" && rejectDuplicate && secs.some((s) => { const h = matchOf(s, name); return h && !h.sub; })) {
      return { ok: false, reason: "duplicate", message: `MCP server already exists: ${name}` };
    }
    const parts = Array.isArray(spec.parts) ? spec.parts : [];
    const rawUrl = String(spec.target && spec.transport && spec.transport !== "stdio" ? spec.target : (spec.url || "")).trim();
    const isRemote = spec.transport ? spec.transport !== "stdio" : Boolean(rawUrl);
    const url = isRemote ? String(spec.url || spec.target || "").trim() : "";
    const cmd = isRemote ? "" : String(spec.command || parts[0] || "").trim();
    const args = isRemote ? [] : (Array.isArray(spec.args) ? spec.args : parts.slice(1));
    if (!url && !cmd) return { ok: false, reason: "missing_target", message: "missing url or command" };

    const wasRemote = Boolean(oldEntry?.url), wasStdio = Boolean(oldEntry?.command);
    const rawApproval = spec.defaultToolsApprovalMode ?? spec.default_tools_approval_mode;
    const dropKeys = [
      ...(isRemote
        ? [...(!wasRemote ? ["cwd", "env_vars"] : []), ...(spec.bearerTokenEnvVar !== undefined ? ["bearer_token_env_var"] : [])]
        : [...(!wasStdio ? ["bearer_token_env_var", "env_http_headers", "oauth"] : []), ...(spec.cwd !== undefined ? ["cwd"] : []), ...(spec.envVars !== undefined ? ["env_vars"] : [])]),
      ...(spec.required !== undefined ? ["required"] : []),
      ...(rawApproval !== undefined ? ["default_tools_approval_mode"] : []),
      ...(spec.startupTimeoutSec !== undefined ? ["startup_timeout_sec"] : []),
      ...(spec.toolTimeoutSec !== undefined ? ["tool_timeout_sec"] : []),
      ...(spec.enabledTools !== undefined ? ["enabled_tools"] : []),
      ...(spec.disabledTools !== undefined ? ["disabled_tools"] : []),
    ];
    const preserved = oldMain ? stripManagedTomlLines(oldMain.lines.slice(1), dropKeys) : [];
    const secKey = tomlKey(name), newMain = [`[mcp_servers.${secKey}]`];
    if (url) {
      newMain.push(`url = ${tomlStr(url)}`);
      if (spec.bearerTokenEnvVar) newMain.push(`bearer_token_env_var = ${tomlStr(spec.bearerTokenEnvVar)}`);
    } else {
      newMain.push(`command = ${tomlStr(cmd)}`);
      if (args.length) newMain.push(`args = [${args.map(tomlStr).join(", ")}]`);
      if (spec.cwd) newMain.push(`cwd = ${tomlStr(spec.cwd)}`);
      if (Array.isArray(spec.envVars) && spec.envVars.length) newMain.push(`env_vars = [${spec.envVars.map(tomlStr).join(", ")}]`);
    }
    const effEnabled = spec.enabled !== undefined ? spec.enabled !== false : (oldEntry ? oldEntry.enabled !== false : true);
    newMain.push(`enabled = ${effEnabled ? "true" : "false"}`);
    if (spec.required === true) newMain.push("required = true");
    if (rawApproval !== undefined && String(rawApproval || "").trim()) newMain.push(`default_tools_approval_mode = ${tomlStr(String(rawApproval).trim())}`);
    if (Number.isFinite(Number(spec.startupTimeoutSec)) && Number(spec.startupTimeoutSec) > 0) newMain.push(`startup_timeout_sec = ${Number(spec.startupTimeoutSec)}`);
    if (Number.isFinite(Number(spec.toolTimeoutSec)) && Number(spec.toolTimeoutSec) > 0) newMain.push(`tool_timeout_sec = ${Number(spec.toolTimeoutSec)}`);
    if (Array.isArray(spec.enabledTools)) newMain.push(`enabled_tools = [${spec.enabledTools.map(tomlStr).join(", ")}]`);
    if (Array.isArray(spec.disabledTools)) newMain.push(`disabled_tools = [${spec.disabledTools.map(tomlStr).join(", ")}]`);
    newMain.push(...preserved);

    const built = [{ header: `mcp_servers.${secKey}`, lines: newMain }];
    const emitSub = (sub, obj, typed = false) => {
      const ents = Object.entries(obj || {}).filter(([k, v]) => k && v !== undefined && v !== null);
      if (ents.length) built.push({ header: `mcp_servers.${secKey}.${sub}`, lines: [`[mcp_servers.${secKey}.${sub}]`, ...ents.map(([k, v]) => `${tomlKey(k)} = ${typed ? fmtTomlVal(v) : tomlStr(v)}`)] });
    };
    if (isRemote) {
      emitSub("http_headers", spec.headers);
      if (spec.envHttpHeaders !== undefined) emitSub("env_http_headers", spec.envHttpHeaders);
      if (spec.oauth !== undefined) emitSub("oauth", spec.oauth, true);
    } else emitSub("env", spec.env);
    if (spec.tools && typeof spec.tools === "object") {
      for (const [tn, tcfg] of Object.entries(spec.tools)) if (tn && tcfg && typeof tcfg === "object" && !Array.isArray(tcfg)) emitSub(`tools.${tomlKey(tn)}`, tcfg, true);
    }
    const replaceEnvHdr = isRemote && spec.envHttpHeaders !== undefined, replaceOauth = isRemote && spec.oauth !== undefined, replaceTools = spec.tools !== undefined;
    const skipSub = (sub) => sub === "env" || sub.startsWith("env.") || sub === "http_headers" || sub === "headers"
      || (replaceEnvHdr && (sub === "env_http_headers" || sub.startsWith("env_http_headers.")))
      || (replaceOauth && (sub === "oauth" || sub.startsWith("oauth.")))
      || (replaceTools && (sub === "tools" || sub.startsWith("tools.")))
      || (!isRemote && !wasStdio && (sub === "env_http_headers" || sub.startsWith("env_http_headers.") || sub === "oauth" || sub.startsWith("oauth.")));
    for (const s of oldSubs) {
      const h = parseMcpSectionHeader(s.header);
      if (!h || skipSub(h.sub)) continue;
      const nh = `mcp_servers.${secKey}.${h.sub}`, body = s.lines.slice(1);
      while (body.length && !body[body.length - 1].trim()) body.pop();
      built.push({ header: nh, lines: [`[${nh}]`, ...body] });
    }
    const firstIdx = secs.findIndex((s) => !!matchOf(s, srcName));
    const kept = secs.filter((s) => !matchOf(s, srcName) && (name === srcName || !matchOf(s, name)));
    if (firstIdx >= 0) kept.splice(Math.min(firstIdx, kept.length), 0, ...built); else kept.push(...built);
    return { ok: true, changed: true, removed: false, text: serializeTomlSections(kept) };
  }

  return { ok: false, reason: "unknown_op", message: `unsupported op: ${op}` };
}

const normSkillPath = (p) => (String(p || "").trim() ? path.resolve(String(p).trim()).replace(/\/+$/, "") : "");

/** 解析 [[skills.config]] 全部条目（多行字符串感知，支持 name/path 与引号键） */
export function parseCodexSkillOverridesFromToml(raw) {
  const byName = {}, byPath = {}, entries = [];
  let inSkill = false, curName = "", curPath = "", curEnabled = true;
  const st = { inTriple: null, stack: [] };
  const flush = () => {
    if (!inSkill || (!curName && !curPath)) return;
    const normP = curPath ? normSkillPath(curPath) : "";
    if (curName) byName[curName] = curEnabled;
    if (normP) byPath[normP] = curEnabled;
    entries.push({ ...(curName ? { name: curName } : {}), ...(normP ? { path: normP } : {}), enabled: curEnabled });
  };
  for (const rawLine of String(raw || "").split(/\r?\n/)) {
    if (st.inTriple !== null || st.stack.length > 0) { scanTomlValueState(rawLine, st); continue; }
    const line = stripTomlComment(rawLine).trim();
    if (!line) continue;
    const sec = matchTomlSectionHeader(line);
    if (sec) { flush(); inSkill = sec.array && sec.header === "skills.config"; curName = ""; curPath = ""; curEnabled = true; continue; }
    const eq = findUnquotedEquals(rawLine);
    if (eq > 0) scanTomlValueState(rawLine.slice(eq + 1), st);
    if (!inSkill || eq <= 0) continue;
    const k = extractSingleKeyName(rawLine), v = stripTomlComment(rawLine.slice(eq + 1)).trim();
    if (k === "name") curName = parseTomlStr(v);
    else if (k === "path") curPath = parseTomlStr(v);
    else if (k === "enabled") curEnabled = v !== "false";
  }
  flush();
  return { byName, byPath, entries };
}

function parseSkillTarget(target) {
  const tName = typeof target === "string" ? target.trim() : String(target?.name || "").trim();
  const rawPaths = [];
  if (typeof target === "object" && target?.path) rawPaths.push(target.path);
  if (typeof target === "object" && Array.isArray(target?.paths)) rawPaths.push(...target.paths);
  const tPaths = [...new Set(rawPaths.map(normSkillPath).filter(Boolean))];
  return { tName, tPath: tPaths[0] || "", tPaths };
}

function inspectSkillConfigSection(s, tName, tPaths) {
  if (s.header !== "[skills.config]") return { matched: false };
  let bName = "", bPath = "", enabledIdx = -1, hasExtra = false;
  const st = { inTriple: null, stack: [] };
  for (let i = 1; i < s.lines.length; i++) {
    const bl = s.lines[i];
    if (st.inTriple !== null || st.stack.length > 0) { scanTomlValueState(bl, st); continue; }
    const eq = findUnquotedEquals(bl);
    if (eq > 0) {
      const k = extractSingleKeyName(bl), v = stripTomlComment(bl.slice(eq + 1)).trim();
      if (k === "name") bName = parseTomlStr(v);
      else if (k === "path") bPath = normSkillPath(parseTomlStr(v));
      else if (k === "enabled") enabledIdx = i;
      else hasExtra = true;
      scanTomlValueState(bl.slice(eq + 1), st);
    }
  }
  const matched = (tPaths.length > 0 && bPath && tPaths.includes(bPath))
    || (!bPath && tName && bName === tName)
    || (!tPaths.length && tName && bName === tName);
  return { matched, bName, bPath, enabledIdx, hasExtra };
}

/** 纯函数无损更新 [[skills.config]]（多行感知 + 多路径别名匹配 + 返还原块快照用于精确回滚） */
export function editCodexSkillOverrideTomlText(raw, target, enabled) {
  const { tName, tPath, tPaths } = parseSkillTarget(target);
  if (!tName && !tPath) return { ok: false, reason: "invalid_target", message: "invalid codex skill override target" };
  const validIn = validateTomlSyntax(raw);
  if (!validIn.ok) return { ok: false, reason: "invalid_toml", message: `invalid config.toml: ${validIn.error}` };
  const secs = splitTomlSections(raw);
  let updatedExisting = false;
  const kept = [], prevBlocks = [];
  for (const s of secs) {
    const info = inspectSkillConfigSection(s, tName, tPaths);
    if (!info.matched) { kept.push(s); continue; }
    prevBlocks.push([...s.lines]);
    if (enabled === false) {
      if (updatedExisting && !info.hasExtra) continue;
      updatedExisting = true;
      const lines = [...s.lines];
      if (info.enabledIdx > 0) lines[info.enabledIdx] = "enabled = false"; else lines.push("enabled = false");
      if (tPath && !info.bPath) lines.splice(1, 0, `path = ${tomlStr(tPath)}`);
      kept.push({ header: s.header, lines });
    } else if (info.hasExtra) {
      const lines = [...s.lines];
      if (info.enabledIdx > 0) lines[info.enabledIdx] = "enabled = true"; else lines.push("enabled = true");
      kept.push({ header: s.header, lines });
    }
  }
  if (enabled === false && !updatedExisting) {
    kept.push({ header: "[skills.config]", lines: ["[[skills.config]]", ...(tPath ? [`path = ${tomlStr(tPath)}`] : []), ...(tName ? [`name = ${tomlStr(tName)}`] : []), "enabled = false"] });
  }
  return { ok: true, text: serializeTomlSections(kept), prevBlocks };
}

/** 按回滚快照精确恢复 [[skills.config]] 原始块（含原先无块、原本已禁用或含扩展字段的情形） */
export function restoreCodexSkillOverrideTomlText(raw, target, prevBlocks = []) {
  const { tName, tPath, tPaths } = parseSkillTarget(target);
  if (!tName && !tPath) return { ok: false, reason: "invalid_target", message: "invalid codex skill override target" };
  const validIn = validateTomlSyntax(raw);
  if (!validIn.ok) return { ok: false, reason: "invalid_toml", message: `invalid config.toml: ${validIn.error}` };
  const kept = splitTomlSections(raw).filter((s) => !inspectSkillConfigSection(s, tName, tPaths).matched);
  for (const lines of Array.isArray(prevBlocks) ? prevBlocks : []) {
    if (Array.isArray(lines) && lines.length) kept.push({ header: "[skills.config]", lines: [...lines] });
  }
  return { ok: true, text: serializeTomlSections(kept) };
}
