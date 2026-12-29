// ─────────────────────────────────────────────────────────────────────
//  codex-turn-approval-payload.mjs —— Codex 审批工具规则、交互载荷归一化与 MCP 参数守卫（L1）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import { judge as ccGuardJudge } from "../guard/cc-guard.mjs";
import { expandBraceVariants, expandShellBraceView, normShellPathToken, splitShellSegmentsWithOps, tokenizeShell } from "./codex-guard-shell.mjs";
import {
  ANDROID_SENSITIVE_SEG_RE, BIDI_OR_ZW_RE, HOME_SENSITIVE_REL, OWN_PRIV_APP_DIRS_SRC,
  SHARED_STORAGE_PRIVATE_RE, SYSTEM_FORBIDDEN_ROOTS,
  collectOwnRuntimePkgs, expandAndroidDataAliases, getSharedStorageRoot, isOwnAppTmpPath, isOwnTmpAncestor,
} from "./codex-guard-rules.mjs";
import { filterLeafForbiddenRoots, isCoarseOwnContainerRoot } from "./codex-guard-bypass-redline.mjs";
import { resolveKernelPath } from "./codex-guard-paths.mjs";
import { enrichFileChangeApproval, isFileChangeTombstoned } from "./codex-events.mjs";
export { isFileChangeTombstoned };
import { privateRoots, zoneOf } from "./pathguard.mjs";

// ── 1. 工具白/黑名单判定（含作用域规则支持） ─────────────────────────

function normalizeToolCategory(name, kind = "") {
  const n = String(name || "").trim().toLowerCase();
  const k = String(kind || "").trim().toLowerCase();
  if (n === "bash" || n === "commandexecution" || n === "exec_command" || n === "shell" || n === "shell_command" || n === "run_command" || n === "run_shell" || k === "execute") return "bash";
  if (n === "applypatch" || n === "apply_patch" || n === "filechange" || n === "edit" || n === "write" || n === "multiedit" || n === "notebookedit" || n === "edit_file" || n === "write_file" || n === "replace_file_content" || n === "multi_replace_file_content" || k === "edit" || k === "write") return "edit";
  if (n === "websearch" || n === "web_search" || n === "search_web") return "websearch";
  if (n === "read" || n === "imageview" || n === "view_image" || n === "read_file" || k === "read") return "read";
  if (n === "grep" || n === "grep_search" || n === "rg") return "grep";
  if (n === "mcp" || (!n && k === "mcp")) return "mcp";
  return n || k || "unknown";
}

function matchGlobPattern(pattern, value) {
  const pat = String(pattern || "").trim();
  const val = String(value || "").trim();
  if (!pat || !val) return false;
  if (pat === "*" || pat === "**") return true;
  // 兼容 Claude/Codex 作用域写法：Bash(git status:*) -> 前缀匹配 "git status"
  const normPat = pat.replace(/:\*$/, " *");
  const escaped = normPat.replace(/[.+^${}()|[\]\\]/g, "\\$&").replace(/\\\*/g, ".*").replace(/\*/g, ".*").replace(/\?/g, ".");
  const re = new RegExp(`^${escaped}$`, "i");
  if (re.test(val)) return true;
  if (pat.endsWith(":*")) {
    const pfx = pat.slice(0, -2).trim();
    if (pfx && (val === pfx || val.startsWith(pfx + " "))) return true;
  }
  return false;
}

function matchUnscopedToolRule(toolName, toolKind, rules) {
  if (!Array.isArray(rules) || !rules.length) return false;
  const cat = normalizeToolCategory(toolName, toolKind);
  const rawLower = String(toolName || "").trim().toLowerCase();
  for (const item of rules) {
    const raw = String(item || "").trim();
    if (!raw || /^[^(]+\(.+\)$/.test(raw)) continue; // 带作用域规则（如 Bash(git status:*)）绝不放宽为整类工具
    const ruleCat = normalizeToolCategory(raw);
    const isMcpTool = cat === "mcp" || rawLower.startsWith("mcp:") || rawLower.startsWith("mcp__") || String(toolKind || "").trim().toLowerCase() === "mcp";
    if (raw.toLowerCase() === rawLower || (ruleCat === "mcp" && isMcpTool) || (ruleCat !== "unknown" && ruleCat === cat)) return true;
  }
  return false;
}

/** 支持无作用域与带作用域规则（如 Bash(git *) / Bash(git status:*) / Edit(src/*) / mcp:srv/*） */
export function matchCodexToolRule(toolName, toolKind = "", rules = [], { command = "", filePath = "" } = {}) {
  if (!Array.isArray(rules) || !rules.length) return false;
  if (matchUnscopedToolRule(toolName, toolKind, rules)) return true;
  const cat = normalizeToolCategory(toolName, toolKind);
  const rawLower = String(toolName || "").trim().toLowerCase();
  for (const item of rules) {
    const raw = String(item || "").trim();
    if (!raw) continue;
    const m = raw.match(/^([^(]+)\((.+)\)$/);
    if (!m) {
      if (raw.includes("*") && matchGlobPattern(raw, toolName)) return true;
      continue;
    }
    const baseRule = m[1].trim();
    const scope = m[2].trim();
    const ruleCat = normalizeToolCategory(baseRule);
    const nameMatches = baseRule.toLowerCase() === rawLower || (ruleCat !== "unknown" && ruleCat === cat);
    if (!nameMatches) continue;
    const target = cat === "bash" ? String(command || "").trim() : String(filePath || "").trim();
    if (target && matchGlobPattern(scope, target)) return true;
  }
  return false;
}

export const isCodexToolAllowed = (toolName, toolKind = "", allowedTools = []) => matchUnscopedToolRule(toolName, toolKind, allowedTools);
export const isCodexToolDisallowed = (toolName, toolKind = "", disallowedTools = []) => matchUnscopedToolRule(toolName, toolKind, disallowedTools);

// ── 2. 交互表单载荷归一化（C1-09） ───────────────────────────────────

export function normalizeUserInputPayload(params) {
  const p = params && typeof params === "object" ? params : {};
  const questions = Array.isArray(p.questions) ? p.questions : [];
  const fields = questions.map((q, idx) => ({
    id: String(q?.id || `q_${idx}`),
    label: String(q?.header || q?.question || q?.label || q?.id || `Question ${idx + 1}`),
    question: String(q?.question || q?.prompt || ""),
    options: Array.isArray(q?.options) ? q.options : [],
    required: q?.required !== false,
    secret: Boolean(q?.isSecret || q?.secret),
  }));
  return { ...p, questions, fields };
}

export function normalizeUserInputAnswers(rawAnswers, questions = []) {
  const src = rawAnswers && typeof rawAnswers === "object" ? rawAnswers : Object.create(null);
  const out = Object.create(null);
  const qList = Array.isArray(questions) ? questions : [];
  for (const [k, v] of Object.entries(src)) {
    let key = k;
    const idxMatch = /^q_(\d+)$/.exec(k);
    const qId = idxMatch && qList[Number(idxMatch[1])]?.id ? String(qList[Number(idxMatch[1])].id) : "";
    if (qId && !Object.hasOwn(src, qId)) key = qId;
    if (v && typeof v === "object" && Array.isArray(v.answers)) {
      out[key] = { answers: v.answers.map((x) => String(x ?? "")) };
    } else if (Array.isArray(v)) {
      out[key] = { answers: v.map((x) => String(x ?? "")) };
    } else if (v !== undefined && v !== null) {
      out[key] = { answers: [String(v)] };
    }
  }
  return Object.setPrototypeOf(out, Object.prototype);
}

export function normalizeElicitationPayload(params) {
  const p = params && typeof params === "object" ? params : {};
  const schema = p.requestedSchema && typeof p.requestedSchema === "object" ? p.requestedSchema : {};
  const props = schema.properties && typeof schema.properties === "object" ? schema.properties : {};
  const reqSet = new Set(Array.isArray(schema.required) ? schema.required : []);
  const fields = Object.entries(props).map(([id, spec]) => ({
    id,
    label: String(spec?.title || id),
    description: String(spec?.description || ""),
    type: String(spec?.type || "string"),
    enum: Array.isArray(spec?.enum) ? spec.enum : null,
    default: spec?.default,
    required: reqSet.has(id),
  }));
  return { ...p, requestedSchema: schema, fields };
}

function firstNonEmpty(...vals) {
  for (const v of vals) {
    if (v == null) continue;
    const s = String(v).trim();
    if (s) return s;
  }
  return "";
}

/** 识别新版 codex-rs 经 mcpServer/elicitation/request 路由的无字段 MCP 工具审批（fail-closed：带表单字段或 URL 模式一律返回 null） */
export function extractMcpToolApprovalFromElicitation(params) {
  if (!params || typeof params !== "object" || Array.isArray(params)) return null;
  const meta = params._meta;
  if (!meta || typeof meta !== "object" || Array.isArray(meta)) return null;
  if (String(meta.codex_approval_kind || "").trim() !== "mcp_tool_call") return null;
  const rawMode = params.mode == null ? "" : String(params.mode).trim().toLowerCase();
  if (rawMode && rawMode !== "form") return null;
  if (typeof params.url === "string" && params.url.trim()) return null;
  const schema = params.requestedSchema;
  if (schema != null) {
    if (typeof schema !== "object" || Array.isArray(schema)) return null;
    if (schema.type != null && String(schema.type).trim().toLowerCase() !== "object") return null;
    if (schema.oneOf || schema.anyOf || schema.allOf || schema.$ref) return null;
    const props = schema.properties;
    if (props != null && (typeof props !== "object" || Array.isArray(props) || Object.keys(props).length > 0)) return null;
    if (Array.isArray(schema.required) && schema.required.length > 0) return null;
  }
  const server = firstNonEmpty(params.serverName, params.server);
  const tool = firstNonEmpty(meta.tool_name, params.toolName, params.tool);
  if (!server || !tool) return null;
  const mcpToolName = `mcp:${server}/${tool}`;
  const rawParams = meta.tool_params ?? meta.tool_params_display ?? params.arguments;
  const { args, rawFallback } = normalizeMcpArguments(rawParams);
  const description = String(meta.tool_description || "").trim();
  const title = String(meta.tool_title || "").trim();
  const message = String(params.message || "").trim();
  const annotations = meta.tool_annotations && typeof meta.tool_annotations === "object" && !Array.isArray(meta.tool_annotations)
    ? meta.tool_annotations
    : null;
  return { server, tool, mcpToolName, args, rawFallback, description, title, message, annotations };
}

// ── 3. MCP 参数归一化与敏感守卫 ──────────────────────────────────────

const MCP_ARG_MAX_ITEMS = 128;
const MCP_ARG_MAX_DEPTH = 6;

export function normalizeMcpArguments(rawArgs) {
  if (typeof rawArgs === "string") {
    const trimmed = rawArgs.trim();
    if (!trimmed) return { args: {}, rawFallback: "" };
    try {
      const parsed = JSON.parse(trimmed);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) return { args: parsed, rawFallback: "" };
      return { args: { _raw: trimmed, ...(parsed !== undefined ? { value: parsed } : {}) }, rawFallback: trimmed };
    } catch {
      /* 非法 JSON 字符串按原始串送检（fail-closed） */
      return { args: { _raw: trimmed }, rawFallback: trimmed };
    }
  }
  if (rawArgs && typeof rawArgs === "object") return { args: rawArgs, rawFallback: "" };
  return { args: {}, rawFallback: "" };
}

function collectArgStrings(val, state = { items: [], truncated: false }, depth = 0, keyHint = "") {
  if (val == null) return state;
  if (depth > MCP_ARG_MAX_DEPTH) {
    state.truncated = true;
    return state;
  }
  if (typeof val === "string") {
    const s = val.trim();
    if (!s) return state;
    if (state.items.length >= MCP_ARG_MAX_ITEMS) {
      state.truncated = true;
      return state;
    }
    state.items.push({ value: s, key: keyHint });
    return state;
  }
  if (Array.isArray(val)) {
    for (const item of val) {
      if (state.items.length >= MCP_ARG_MAX_ITEMS) {
        if (item != null) state.truncated = true;
        break;
      }
      collectArgStrings(item, state, depth + 1, keyHint);
    }
    return state;
  }
  if (typeof val === "object") {
    const entryKey = typeof val.name === "string" && val.name.trim() ? val.name.trim() : "";
    for (const [k, v] of Object.entries(val)) {
      if (state.items.length >= MCP_ARG_MAX_ITEMS) {
        if (v != null) state.truncated = true;
        break;
      }
      collectArgStrings(v, state, depth + 1, k === "value" && entryKey ? entryKey : k);
    }
  }
  return state;
}

const MCP_RO_ALWAYS_BLOCK_RE = /(?:\/api\/(?:perm\/mode|safe-mode|guard\/bypass-all|providers\/save|ext\/hooks(?:\/(?:save|test))?|term\/new)\b|(?:^|[\/\s"'=~@<>:])\.ccapp-(?:safe-mode|noguard)\b|\.(?:claude|gemini(?:\/antigravity-cli)?)\/settings(?:\.local)?\.json\b|\.gemini\/config\/mcp_config\.json\b)/i;

function checkMcpStringValue(rawVal, forbiddenRoots, checkBash, targetsPrivateCreds, isReadOnly = false) {
  const normVal = normShellPathToken(rawVal), src = normVal || rawVal;
  const braceRes = expandBraceVariants(src, 32), viewRes = expandShellBraceView(src, 32);
  const cands = [...new Set([rawVal, normVal, ...braceRes.variants, ...(viewRes.text ? [viewRes.text] : [])].filter(Boolean))];
  for (const cand of cands) {
    if (isReadOnly && MCP_RO_ALWAYS_BLOCK_RE.test(cand)) return { cat: "prompt:mcp_control_or_settings", what: rawVal.slice(0, 80) };
    const pathHit = ccGuardJudge(isReadOnly ? "Read" : "Write", { file_path: cand });
    if (pathHit) return pathHit;
    if (checkBash) {
      const cmdHit = ccGuardJudge("Bash", { command: cand });
      if (cmdHit) return cmdHit;
    }
    if (targetsPrivateCreds(cand, forbiddenRoots)) return { cat: "secret:private_creds", what: rawVal.slice(0, 80) };
  }
  if (braceRes.truncated || viewRes.truncated) return { cat: "mcp:brace_truncated", what: rawVal.slice(0, 80) };
  return null;
}

export function judgeMcpToolCallGuard(server, tool, args, forbiddenRoots, rawFallback = "", targetsPrivateCreds = () => false, { isDeviceServer = false, isReadOnly = false } = {}) {
  const normSrv = String(server || "").trim().toLowerCase().replace(/^mcp__/, "");
  const normTool = String(tool || "").trim().toLowerCase();
  const direct = ccGuardJudge(`mcp__${server}__${tool}`, args)
    || (normSrv && normTool && (normSrv !== server || normTool !== tool) ? ccGuardJudge(`mcp__${normSrv}__${normTool}`, args) : null)
    || (isDeviceServer && normTool ? ccGuardJudge(`mcp__device__${normTool}`, args) : null)
    || ccGuardJudge(tool, args);
  const directIsDevice = Boolean(direct && /^device:/.test(String(direct.cat || "")));
  if (direct && !directIsDevice) return direct;
  if (rawFallback) {
    const rawHit = checkMcpStringValue(rawFallback, forbiddenRoots, true, targetsPrivateCreds, false);
    if (rawHit) return rawHit;
  }
  const cmdKeyRe = /^(?:cmd|command|commandline|shell|script|exec)$/i;
  const collected = collectArgStrings(args);
  const roCheck = Boolean(isReadOnly && !isDeviceServer);
  for (const { value, key } of collected.items) {
    const hit = checkMcpStringValue(value, forbiddenRoots, cmdKeyRe.test(key), targetsPrivateCreds, roCheck);
    if (hit) return hit;
  }
  if (collected.truncated) return { cat: "mcp:args_truncated", what: `${server}/${tool} arguments exceeded inspection limit` };
  return direct || null;
}

// ── 4. bypassPermissions 下宽泛目录判定与 item/permissions 安全校验 ──

const BROAD_GRANT_EXACT = new Set(["/", "/tmp", "/private/tmp", "/data/local/tmp", "/sdcard", "/storage", "/storage/emulated", "/storage/emulated/0", "/storage/self", "/storage/self/primary"]);
export const BROAD_STORAGE_ANDROID_RE = /^\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary|[0-9a-f]{4}-[0-9a-f]{4}))\/android$/i;

export function isBroadGrantRoot(canonPath, ownPkgs) {
  const p = String(canonPath || "").replace(/\\/g, "/").replace(/\/+$/, "") || "/";
  if (BROAD_GRANT_EXACT.has(p) || BROAD_STORAGE_ANDROID_RE.test(p)) return true;
  const shRoot = getSharedStorageRoot(p);
  if (shRoot && p === shRoot.replace(/\/+$/, "")) return true;
  if (isCoarseOwnContainerRoot(p, ownPkgs)) return true;
  if (isOwnAppTmpPath(p, ownPkgs) && p.replace(/(\/files\/usr\/tmp|\/(?:us|u|usrlink\d*)\/tmp)$/i, "") !== p) return true;
  return false;
}

const SAFE_PERMISSION_TOP_KEYS = new Set(["fileSystem", "file_system", "network"]);

/**
 * 校验 item/permissions/requestApproval 载荷是否属于全部放行模式可安全自动授予的范围：
 * 仅允许已知的 network / fileSystem(read/write) 权限；未知键、双键混用、空载荷、宽泛根目录或任一越界/私有敏感路径一律 fail-closed。
 */
export function isSafeBypassPermissionRequest(params, {
  cwd = "",
  addDirs = [],
  forbiddenRoots = [],
  verifyTarget = () => ({ ok: false }),
  verifyReadTarget = null,
  targetsPrivateCreds = () => true,
  isBroadRoot = () => false,
} = {}) {
  const perms = params?.permissions;
  if (!perms || typeof perms !== "object" || Array.isArray(perms)) return false;
  const topKeys = Object.keys(perms).filter((k) => perms[k] !== undefined && perms[k] !== null);
  if (!topKeys.length) return false;
  for (const k of topKeys) {
    if (!SAFE_PERMISSION_TOP_KEYS.has(k)) return false;
  }
  if (perms.fileSystem != null && perms.file_system != null) return false;
  if (perms.network !== undefined && perms.network !== null) {
    if (typeof perms.network !== "object" || Array.isArray(perms.network)) return false;
    const nk = Object.keys(perms.network).filter((k) => perms.network[k] !== undefined && perms.network[k] !== null);
    if (!nk.length || nk.some((k) => k !== "enabled")) return false;
    if (typeof perms.network.enabled !== "boolean") return false;
  }
  const fsObj = perms.fileSystem ?? perms.file_system;
  if (fsObj !== undefined && fsObj !== null) {
    if (typeof fsObj !== "object" || Array.isArray(fsObj)) return false;
    const fk = Object.keys(fsObj).filter((k) => fsObj[k] !== undefined && fsObj[k] !== null);
    if (!fk.length || fk.some((k) => k !== "read" && k !== "write")) return false;
    let sawPath = false;
    for (const field of ["read", "write"]) {
      const list = fsObj[field];
      if (list === undefined || list === null) continue;
      if (!Array.isArray(list)) return false;
      const isRead = field === "read";
      const guardTool = isRead ? "Read" : "Write";
      const checkTarget = isRead && typeof verifyReadTarget === "function" ? verifyReadTarget : verifyTarget;
      for (const rawPath of list) {
        if (typeof rawPath !== "string" || !rawPath.trim()) return false;
        const p = rawPath.trim(), normP = p.replace(/\\/g, "/");
        if (!normP.startsWith("/") || normP.startsWith("~") || normP.includes("$") || normP.split("/").includes("..")) return false;
        const credOpts = { workspaceRoot: cwd, cwd, addDirs, isBypass: true, isCommand: false, forceMutating: !isRead };
        if (ccGuardJudge(guardTool, { file_path: p })) return false;
        if (targetsPrivateCreds(p, forbiddenRoots, credOpts)) return false;
        const chk = checkTarget(p);
        if (!chk?.ok || !chk.canonicalPath) return false;
        if (isBroadRoot(chk.canonicalPath)) return false;
        if (ccGuardJudge(guardTool, { file_path: chk.canonicalPath })) return false;
        if (targetsPrivateCreds(chk.canonicalPath, forbiddenRoots, credOpts)) return false;
        sawPath = true;
      }
    }
    if (!sawPath && !(perms.network && typeof perms.network.enabled === "boolean")) return false;
  }
  return true;
}

/** 解析 Codex write_stdin 审批载荷（全量解析多旗标与多余参数，绝不提前截断，严防隐蔽命令逃逸） */
export function extractWriteStdinPayload(rawCmd, cmdArr = null) {
  const rawStr = String(rawCmd || "").trim();
  if (!Array.isArray(cmdArr)) {
    const split = splitShellSegmentsWithOps(rawStr);
    if (split.segs.length !== 1 || split.subshells.length > 0 || split.segs[0]?.nextOp) return { valid: false, isControlSignal: false, text: rawStr };
  }
  const toks = Array.isArray(cmdArr) ? cmdArr.map((x) => String(x ?? "")) : tokenizeShell(rawStr);
  if (!toks || toks.length < 2) return { valid: false, isControlSignal: false, text: rawStr };
  if (path.posix.basename(toks[0]) !== "write_stdin") return { valid: false, isControlSignal: false, text: rawStr };
  const payloads = [], extras = [];
  const metaEq = /^--?(?:session[-_]?id|id|yield[-_]?time[-_]?ms|max[-_]?output[-_]?tokens)=(.*)$/i;
  const metaFl = /^--?(?:session[-_]?id|id|yield[-_]?time[-_]?ms|max[-_]?output[-_]?tokens)$/i;
  for (let i = 1; i < toks.length; i++) {
    const t = toks[i], meq = metaEq.exec(t);
    if (/^--?(?:chars|input|text|data)=/i.test(t)) { payloads.push(t.slice(t.indexOf("=") + 1)); continue; }
    if (/^--?(?:chars|input|text|data)$/i.test(t) && i + 1 < toks.length) { payloads.push(toks[++i]); continue; }
    if (meq) { if (!/^[\w.:-]+$/.test(meq[1])) extras.push(t); continue; }
    if (metaFl.test(t) && i + 1 < toks.length) { const v = toks[++i]; if (!/^[\w.:-]+$/.test(v)) extras.push(t, v); continue; }
    if (t === "--") { extras.push(...toks.slice(i + 1)); break; }
    extras.push(t);
  }
  const single = (payloads.length === 1 && !extras.length) ? payloads[0] : (!payloads.length && extras.length === 1 ? extras[0] : null);
  const valid = (payloads.length > 0 || extras.length > 0) && payloads.length <= 1 && !(payloads.length > 0 && extras.length > 0);
  const text = [...payloads, ...(extras.length ? [extras.join(" ")] : [])].join("\n").replace(/[\r\n]+$/g, "");
  return { valid, isControlSignal: single !== null && /^[\x03\x04]$/.test(single), text };
}

/** 统一校验 ApplyPatch 全部源路径与 movePath/move_path 目标：路径边界 + 规范/别名/相对路径黑名单 + cc-guard 敏感写守卫 */
export function evaluateApplyPatchChanges(changes, {
  cwd = "", verifyTarget = () => ({ ok: false }), disallowedTools = [], allowedTools = [], hasAllowedList = false,
} = {}) {
  const normCwd = String(cwd || "").trim().replace(/\\/g, "/").replace(/\/+$/, "");
  const cwdBases = new Set(normCwd ? expandAndroidDataAliases(normCwd) : []);
  if (normCwd) { try { for (const a of expandAndroidDataAliases(fs.realpathSync.native(normCwd).replace(/\\/g, "/").replace(/\/+$/, ""))) cwdBases.add(a); } catch { /* 未建目录回落词法 cwd */ } }
  const patchTargetsOf = (ch) => {
    const u = [...new Set([ch?.path, ch?.filePath, ch?.kind?.movePath, ch?.kind?.move_path, ch?.movePath, ch?.move_path].filter((x) => typeof x === "string" && x.length > 0))];
    return u.length ? u : [""];
  };
  const candPathsOf = (rawTarget, canonicalPath) => {
    const out = new Set();
    for (const p of [rawTarget, canonicalPath, ...(canonicalPath ? expandAndroidDataAliases(canonicalPath) : [])]) {
      if (!p || typeof p !== "string") continue;
      const n = p.replace(/\\/g, "/");
      out.add(n);
      if (n.startsWith("./")) out.add(n.slice(2));
      for (const base of cwdBases) {
        if (n === base || n.startsWith(`${base}/`)) {
          const rel = n.slice(base.length).replace(/^\/+/, "");
          if (rel) { out.add(rel); out.add(`./${rel}`); }
        }
      }
    }
    return [...out];
  };
  let ccHit = null;
  let allAllowed = Boolean(hasAllowedList && Array.isArray(changes) && changes.length > 0);
  for (const ch of Array.isArray(changes) ? changes : []) {
    for (const target of patchTargetsOf(ch)) {
      const check = verifyTarget(target);
      if (!check?.ok) return { action: "decline", target, reason: check?.reason || "PRIVATE_ZONE" };
      const cands = candPathsOf(target, check.canonicalPath || "");
      if (cands.some((fp) => matchCodexToolRule("ApplyPatch", "edit", disallowedTools, { filePath: fp }))) {
        return { action: "decline", target, reason: "DISALLOWED_TOOL_RULE" };
      }
      if (allAllowed && !cands.some((fp) => matchCodexToolRule("ApplyPatch", "edit", allowedTools, { filePath: fp }))) allAllowed = false;
      if (!ccHit) {
        for (const fp of [target, check.canonicalPath || ""]) {
          if (!fp) continue;
          const hit = ccGuardJudge("Write", { file_path: fp });
          if (hit) { ccHit = hit; break; }
        }
      }
    }
  }
  return { action: ccHit ? "guard_prompt" : "ok", ccHit, allowedByList: allAllowed };
}

// ── 5. 权限模式映射、敏感根构建与交互式 bypass 路径守卫 ───────────────

/** acceptEdits 严禁映射为 auto（避免自动执行 npm/pytest/cargo/git commit），仅在 ApplyPatch 分支放行工作区内编辑 */
export function mapCodexGuardMode(mode) {
  if (mode === "plan" || mode === "dontAsk" || mode === "auto") return mode;
  return mode === "bypassPermissions" ? "bypass" : "strict";
}

function expandRootCandidates(p) {
  const out = new Set(), res = path.resolve(p).replace(/\/+$/, "") || "/";
  for (const a of expandAndroidDataAliases(res)) out.add(a);
  try { for (const a of expandAndroidDataAliases(fs.realpathSync.native(res).replace(/\/+$/, "") || "/")) out.add(a); } catch { /* 未建目录回落词法路径 */ }
  return [...out];
}

export function isUnderRoot(targetPath, roots) {
  if (!targetPath || !Array.isArray(roots) || !roots.length) return false;
  const targetCands = expandRootCandidates(targetPath);
  for (const r of roots) {
    if (!r || typeof r !== "string") continue;
    for (const rc of expandRootCandidates(r)) {
      const pfx = rc === "/" ? "/" : `${rc}/`;
      if (targetCands.some((t) => t === rc || t.startsWith(pfx))) return true;
    }
  }
  return false;
}

export function buildForbiddenRoots(cwd, extra = []) {
  const exemptWs = Boolean(cwd) && zoneOf(cwd) === "workspace";
  const priv = privateRoots().filter((r) => !(exemptWs && isUnderRoot(cwd, [r]) && !isUnderRoot(r, [cwd])));
  const homeSens = CFG.home ? HOME_SENSITIVE_REL.map((rel) => path.join(CFG.home, rel)) : [];
  const rtSens = CFG.runtime ? ["app", "gw", "bin", ".priv"].map((s) => path.join(CFG.runtime, s)) : [];
  return [...new Set([...extra, ...priv, ...homeSens, ...rtSens].filter(Boolean))];
}

export function normalizeAddDirs(addDirs, forbiddenRoots = []) {
  const out = [], seen = new Set();
  for (const raw of Array.isArray(addDirs) ? addDirs : []) {
    if (typeof raw !== "string" || !raw.trim()) continue;
    let rp = path.resolve(raw.trim());
    try { rp = fs.realpathSync.native(rp); } catch { /* 附加目录尚不存在保留 resolve 路径 */ }
    if (seen.has(rp) || isUnderRoot(rp, forbiddenRoots) || zoneOf(rp) === "private") continue;
    seen.add(rp); out.push(rp);
  }
  return out;
}

const BYPASS_PATH_CTRL_RE = /[\x00-\x1F\x7F]/;
const BYPASS_PATH_OWN_PRIV_RE = new RegExp(`^\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/]+\\/(?:(?:${OWN_PRIV_APP_DIRS_SRC})(?:\\/|$)|files\\/(?:app|gw|bin|\\.priv|loader-bin)(?:\\/|$))`, "i");
const BYPASS_PATH_SENS_WRITE_RE = /(?:^|\/)(?:\.git\/(?:config|hooks(?:\/|$)|modules\/.+\/(?:config|hooks(?:\/|$)))|\.codex(?:\/|$)|\.codnexture(?:\/|$)|\.agents(?:\/|$)|\.gemini(?:\/|$)|\.mcp\.json$|\.claude(?:\/|$)|\.(?:bashrc|bash_profile|bash_login|profile|zshrc|zprofile|zshenv|inputrc)$)/i;
const OWN_PKG_ENV_KEYS = ["CCAPP_DATA_DIR", "CCAPP_RUNTIME", "CCAPP_HOME", "CCAPP_WORKSPACE", "CCAPP_PREFIX"];

export function resolveOwnPkgs({ workspaceRoot = "", cwd = "", addDirs = [], fallbackWorkspace = "" } = {}) {
  const pkgs = collectOwnRuntimePkgs({ workspaceRoot, cwd, addDirs });
  if (pkgs.size || OWN_PKG_ENV_KEYS.some((k) => String(process.env[k] || "").trim())) return pkgs;
  return collectOwnRuntimePkgs({ cwd: fallbackWorkspace || CFG.home, workspaceRoot: CFG.runtime });
}

/** 交互式 bypass 下基于黑名单的补丁/读权限路径校验（严拒控制符/未展开变量/../软链/跨包/私有目录/非 home&tmp 写锁/敏感仓库文件与叶子禁止根） */
export function verifyBypassPathTarget(target, { cwd = "", addDirs = [], forbiddenRoots = [], isRead = false, requireAbs = false } = {}) {
  try {
    if (typeof target !== "string" || !target.trim() || target.includes("\0") || BYPASS_PATH_CTRL_RE.test(target) || BIDI_OR_ZW_RE.test(target)) return { ok: false, reason: "INVALID_OR_NULL_BYTE_PATH" };
    const raw = target.trim().replace(/\\/g, "/");
    if (raw.startsWith("~") || raw.includes("$") || (requireAbs && !raw.startsWith("/"))) return { ok: false, reason: "INVALID_OR_UNEXPANDED_PATH" };
    if (raw.split("/").includes("..")) return { ok: false, reason: "DOTDOT_SEGMENT_FORBIDDEN" };
    const baseCwd = String(cwd || "").trim().replace(/\\/g, "/");
    if (!raw.startsWith("/") && !baseCwd) return { ok: false, reason: "INVALID_WORKSPACE_ROOT" };
    const kernel = resolveKernelPath(raw, baseCwd);
    if (kernel.resolveError) return { ok: false, reason: "PATH_RESOLVE_FAILED" };
    if (kernel.followedSymlink) return { ok: false, reason: "SYMLINK_COMPONENT_BLOCKED" };
    const lex = (raw.startsWith("/") ? path.posix.normalize(raw) : path.posix.resolve(baseCwd, raw)).replace(/\/+$/, "") || "/";
    const ownPkgs = resolveOwnPkgs({ cwd, addDirs });
    const allCands = [...new Set([...kernel.visited, kernel.finalPath, lex].flatMap(expandAndroidDataAliases))];
    const isSafeOwnTmp = !kernel.followedSymlink && allCands.every((c) => isOwnAppTmpPath(c, ownPkgs));
    const forbSet = [...new Set([...SYSTEM_FORBIDDEN_ROOTS, ...filterLeafForbiddenRoots(forbiddenRoots, ownPkgs)].flatMap(expandRootCandidates))]
      .filter((fc) => !(isSafeOwnTmp && isOwnTmpAncestor(fc, ownPkgs)));
    for (const cand of allCands) {
      const dm = /^\/data\/(?:user(?:_de)?\/\d+|data)\/([^/]+)(?:\/(.*))?$/i.exec(cand);
      if (dm) {
        const pkg = dm[1].toLowerCase(), sub = dm[2] || "";
        if (!ownPkgs.has(pkg)) return { ok: false, reason: "APP_PRIVATE_STORAGE_BLOCKED" };
        if (!sub || /^files$/i.test(sub) || BYPASS_PATH_OWN_PRIV_RE.test(cand)
          || (!isRead && !/^(?:files\/home\/.+|(?:files\/usr|us|u|usrlink\d*)\/tmp(?:\/|$))/i.test(sub))) return { ok: false, reason: "APP_PRIVATE_STORAGE_BLOCKED" };
      } else if (/^\/data(?:\/|$)/i.test(cand) && !/^\/data\/local\/tmp(?:\/|$)/i.test(cand)) return { ok: false, reason: "APP_PRIVATE_STORAGE_BLOCKED" };
      if (SHARED_STORAGE_PRIVATE_RE.test(cand) || BROAD_STORAGE_ANDROID_RE.test(cand)) return { ok: false, reason: "APP_PRIVATE_STORAGE_BLOCKED" };
      if (ANDROID_SENSITIVE_SEG_RE.test(cand) || (!isRead && BYPASS_PATH_SENS_WRITE_RE.test(cand))) return { ok: false, reason: "SENSITIVE_REPO_TARGET_BLOCKED" };
      if (forbSet.some((fc) => cand === fc || cand.startsWith(fc === "/" ? "/" : `${fc}/`))) return { ok: false, reason: "SENSITIVE_SYSTEM_OR_APP_DIR_BLOCKED" };
      if (ccGuardJudge(isRead ? "Read" : "Write", { file_path: cand })) return { ok: false, reason: "SENSITIVE_REPO_TARGET_BLOCKED" };
    }
    return { ok: true, canonicalPath: kernel.finalPath };
  } catch (err) { return { ok: false, reason: `FAIL_CLOSED_EXCEPTION: ${err?.message || "unknown"}` }; }
}

/** 补丁审批事件一致性等待：审批先于 item/started 到达时短暂等待变更明细（命中即唤醒；超时仍缺失返回 missingDiff） */
export async function waitForFileChangeApproval(params, state, timeoutMs = 200) {
  const first = enrichFileChangeApproval(params, state);
  const id = String(first.itemId || "");
  if (first.tombstoned || !first.missingDiff || !id || !state?.pendingFileChangeWaiters || !(timeoutMs > 0)) return first;
  await new Promise((resolve) => {
    let done = false;
    const finish = () => { if (!done) { done = true; clearTimeout(timer); resolve(); } };
    const timer = setTimeout(() => {
      const list = state.pendingFileChangeWaiters.get(id);
      if (list) {
        const rest = list.filter((f) => f !== finish);
        if (rest.length) state.pendingFileChangeWaiters.set(id, rest);
        else state.pendingFileChangeWaiters.delete(id);
      }
      finish();
    }, timeoutMs);
    const arr = state.pendingFileChangeWaiters.get(id) || [];
    arr.push(finish);
    state.pendingFileChangeWaiters.set(id, arr);
  });
  return enrichFileChangeApproval(params, state);
}

/** 轻量审批统计记录器：统计审批次数、原因、耗时与重复率（日志绝不输出命令明文与敏感凭据） */
export function createApprovalStatsTracker(logFn, evState = null) {
  const seen = new Map();
  const stats = { total: 0, autoAllow: 0, prompted: 0, denied: 0, repeated: 0, totalElapsedMs: 0, reasons: Object.create(null), last: null };
  if (evState && typeof evState === "object") evState.approvalStats = stats;
  return {
    stats,
    record({ method, mode, key = "", outcome, reason = "policy", startedAt = Date.now() }) {
      const elapsedMs = Math.max(0, Date.now() - startedAt);
      const normKey = `${method}:${String(key || "").slice(0, 120)}`;
      const repeatCount = (seen.get(normKey) || 0) + 1;
      seen.set(normKey, repeatCount);
      stats.total++;
      stats.totalElapsedMs += elapsedMs;
      if (repeatCount > 1) stats.repeated++;
      if (outcome === "auto_allow") stats.autoAllow++;
      else if (outcome === "prompt_allow" || outcome === "prompt_decline") stats.prompted++;
      else stats.denied++;
      stats.reasons[reason] = (stats.reasons[reason] || 0) + 1;
      stats.last = { method, mode, outcome, reason, elapsedMs, repeatCount };
      if (typeof logFn === "function" && (outcome !== "auto_allow" || repeatCount > 1)) {
        try { logFn(`[codex-approval] method=${method} mode=${mode} outcome=${outcome} reason=${reason} ms=${elapsedMs} repeat=${repeatCount}`); } catch { /* 日志回调异常忽略 */ }
      }
    },
  };
}
