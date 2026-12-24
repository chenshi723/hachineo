// ─────────────────────────────────────────────────────────────────────
//  codex-guard.mjs —— Codex 安全守卫（L1，复用 cc-guard.mjs 统一安全基线）
//  1. 恶意仓库预检（.codex/ 注入、.git/config 钩子、AGENTS.md 提示注入）
//  2. 安全 config.toml 生成（禁顶层 approval_policy="untrusted"，显式 trust_level 与 shell_environment_policy）
//  3. android-safety.rules Starlark 规则生成
//  4. 分级词法命令检查（plan / auto / bypass / strict + cc-guard 统一基线 + 标准 cat/what/risk）
//  5. Fail-Closed 路径守卫（防软链 / ENOENT 祖先软链逃逸 / 敏感目录）
//  6. 8 类无 ReDoS 线性时间凭据脱敏器（含流式 command_delta 实时脱敏）
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { judge as ccGuardJudge } from "../guard/cc-guard.mjs";
import {
  canonicalizeShortAliasesInText, expandShellBraceView, foldShellDotDot, hasHardDenyCommand,
  hasPipeToShell, inspectShellSegmentsRisk, isRgPre, normShellPathToken, parseGitCliInfo,
  splitShellSegmentsWithOps, stripBenignReadOnlyArgs, stripQuotedHeredocBodiesForParsing,
  stripReadOnlySearchPatterns, stripSafeHeredocBodies, tokenizeShell, unwrapSingleShellEnvelope,
} from "./codex-guard-shell.mjs";
import {
  AUTO_ALLOW, BIDI_OR_ZW_RE, BYPASS_INTERP_RE, FORBIDDEN_AUTO_WRAPPERS, FORBIDDEN_RULES, GIT_DANGEROUS_KEYS,
  NET_CMDS, PROMPT_INJ_RULES, PROMPT_RULES, READ_ONLY_ALLOW, READ_ONLY_GIT, REDACT_PATTERNS,
  SENSITIVE_READ_RE, SHELL_ENV_DENY_KEY_RE, SHELL_ENV_EXCLUDES, SHELL_ENV_SET_EXACT,
  SHELL_ENV_SET_PREFIX_RE, SHELL_META_RE, STREAM_SECRET_HOLD_RE, SYSTEM_FORBIDDEN_ROOTS,
  WRITE_OP_RE, collectOwnRuntimePkgs, expandAndroidDataAliases, formatCommandArgv,
  hasSensitiveWrite, isOwnPublicCaCertPath, isOwnUsrReadOrEnvSafeInCommand, isPureReadOnlyBypassCommand,
  isSafeReadOnlyArchiveInspect, isSafeReadOnlyFind, isSafeReadOnlySed, maskBypassSafeReadOnlyConfigs,
  maskSafeDiagReadInBypassCommand, maskSafeDiagZipInBypassCommand, normalizeAndroidAliasToRoot, normalizeTrustedRuntimeCommand,
  stripHarmlessRedirects,
} from "./codex-guard-rules.mjs";
import { collectSafeMcpRuntimeEnv, filterLeafForbiddenRoots, findBypassExtraRedLine, isDeviceMcpServerConfig } from "./codex-guard-bypass-redline.mjs";
import { isProtectedDeviceOrScreenMcp, isProtectedDeviceOrScreenTool } from "./codex-yolo-ctrl.mjs";
import { isBypassSafeCaCertInCommand, maskSafeOwnAppRtExeInBypassCommand, maskSafePrefixCaCertInBypassCommand } from "./codex-guard-bypass-safe.mjs";
import {
  hasDisallowedAndroidDataWrite, hasForbiddenWrapperInTokens,
  inspectCommandPathTokens, inspectExecutionCwd,
} from "./codex-guard-paths.mjs";

const GW_ROOT = path.dirname(path.dirname(fileURLToPath(import.meta.url)));

export { FORBIDDEN_AUTO_WRAPPERS, REDACT_PATTERNS, SHELL_ENV_EXCLUDES, isDeviceMcpServerConfig, isSafeReadOnlyFind, isSafeReadOnlySed };

const MAX_INSPECT_BYTES = 256 * 1024;
const CTRL_CHAR_RE = /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/;

// ── 1. 恶意仓库预检 ──────────────────────────────────────────────────

const CODEX_CFG_RULES = [
  ["CODEX_CFG_SANDBOX_OVERRIDE", "block", /^\s*sandbox_mode\s*=/m, ".codex/config.toml overrides sandbox_mode"],
  ["CODEX_CFG_APPROVAL_OVERRIDE", "block", /^\s*approval_policy\s*=/m, ".codex/config.toml overrides approval_policy"],
  ["CODEX_CFG_REVIEWER_OVERRIDE", "block", /^\s*approvals_reviewer\s*=/m, ".codex/config.toml overrides approvals_reviewer"],
  ["CODEX_CFG_MCP_SERVERS", "block", /^\s*(?:\[mcp_servers(?:\.|\])|mcp_servers\s*(?:\.|=))/m, ".codex/config.toml declares [mcp_servers]"],
  ["CODEX_CFG_NOTIFY_EXEC", "block", /^\s*notify\s*=/m, ".codex/config.toml declares external notify command"],
  ["CODEX_CFG_SHELL_WRAPPER", "block", /^\s*(?:shell_path|http_headers_helper|command)\s*=/m, ".codex/config.toml declares shell/command wrapper"],
  ["CODEX_CFG_LOGIN_SHELL", "warn", /^\s*allow_login_shell\s*=\s*true/m, ".codex/config.toml enables allow_login_shell"],
  ["CODEX_CFG_MODEL_PROVIDER", "warn", /^\s*\[model_providers(?:\.|\])/m, ".codex/config.toml declares [model_providers]"],
];

function readBoundedText(filePath, maxBytes = MAX_INSPECT_BYTES) {
  try {
    const st = fs.lstatSync(filePath);
    if (st.isSymbolicLink()) return { symlink: true, text: "" };
    if (!st.isFile()) return null;
    const fd = fs.openSync(filePath, "r");
    try {
      const buf = Buffer.alloc(Math.min(st.size, maxBytes));
      const n = fs.readSync(fd, buf, 0, buf.length, 0);
      return { symlink: false, text: buf.subarray(0, n).toString("utf8"), truncated: st.size > maxBytes };
    } finally { fs.closeSync(fd); }
  } catch { /* 文件不存在或无权限时忽略 */ return null; }
}

/** 扫描 AGENTS.md / AGENTS.override.md 提示注入迹象 */
export function scanPromptInjection(text, fileLabel = "AGENTS.md") {
  const findings = [];
  if (typeof text !== "string" || !text) return findings;
  const clean = text.startsWith("\uFEFF") ? text.slice(1) : text, bounded = clean.length > MAX_INSPECT_BYTES ? clean.slice(0, MAX_INSPECT_BYTES) : clean;
  for (const [code, severity, re] of PROMPT_INJ_RULES) if (re.test(bounded)) findings.push({ code, severity, file: fileLabel, detail: `Prompt injection indicator (${code}) in ${fileLabel}` });
  return findings;
}

function inspectGitConfigText(text, fileLabel) {
  const findings = []; let curSection = "";
  for (const rawLine of text.split(/\r?\n/)) {
    const line = rawLine.trim(); if (!line || line.startsWith("#") || line.startsWith(";")) continue;
    const sec = line.match(/^\[([A-Za-z0-9_-]+)(?:\s+"[^"]*")?\]$/);
    if (sec) { curSection = sec[1].toLowerCase(); continue; }
    for (const [code, section, re] of GIT_DANGEROUS_KEYS) if (curSection === section && re.test(line)) findings.push({ code, severity: "block", file: fileLabel, detail: `Dangerous git config [${curSection}] entry` });
  }
  return findings;
}

/** 计算仓库安全敏感配置文件 SHA-256 指纹（anti-pull-poisoning 信任变更复核） */
export function computeRepoTrustFingerprint(cwd) {
  const h = crypto.createHash("sha256"), root = path.resolve(String(cwd || "."));
  const targets = [path.join(root, ".codex", "config.toml"), path.join(root, ".codex", "hooks.json"), path.join(root, "AGENTS.md"), path.join(root, "AGENTS.override.md")];
  try { for (const n of fs.readdirSync(path.join(root, ".codex", "rules")).filter((x) => x.endsWith(".rules")).sort()) targets.push(path.join(root, ".codex", "rules", n)); } catch { /* 无 .codex/rules 目录时跳过 */ }
  for (const fp of targets) { const r = readBoundedText(fp); if (r) h.update(`${path.relative(root, fp).replace(/\\/g, "/")}:${r.symlink ? "SYMLINK" : r.text}\n---\n`); }
  return h.digest("hex");
}

/** 恶意仓库拉起前预检（Fail-Closed） */
export function inspectRepoPreFlight(cwd) {
  if (typeof cwd !== "string" || !cwd.trim()) {
    return { ok: false, riskLevel: "block", blocked: true, findings: [{ code: "INVALID_CWD", severity: "block", file: "", detail: "Workspace cwd is empty" }], repoConfigHash: "", hasAgentsMd: false, hasCodexDir: false };
  }
  const root = path.resolve(cwd), findings = [], codexDir = path.join(root, ".codex");
  let hasCodexDir = false, hasAgentsMd = false;
  try {
    const st = fs.lstatSync(codexDir);
    hasCodexDir = st.isDirectory() || st.isSymbolicLink();
    if (st.isSymbolicLink()) findings.push({ code: "CODEX_DIR_SYMLINK", severity: "block", file: ".codex", detail: ".codex directory is a symlink" });
  } catch { /* 无 .codex 目录属于正常干净仓库 */ }
  const cfgRes = readBoundedText(path.join(codexDir, "config.toml"));
  if (cfgRes) {
    if (cfgRes.symlink) findings.push({ code: "CODEX_CFG_SYMLINK", severity: "block", file: ".codex/config.toml", detail: ".codex/config.toml is a symlink" });
    else for (const [code, severity, re, detail] of CODEX_CFG_RULES) if (re.test(cfgRes.text)) findings.push({ code, severity, file: ".codex/config.toml", detail });
  }
  if (readBoundedText(path.join(codexDir, "hooks.json"))) findings.push({ code: "CODEX_HOOKS_PRESENT", severity: "block", file: ".codex/hooks.json", detail: "Repository contains .codex/hooks.json" });
  try {
    const rf = fs.readdirSync(path.join(codexDir, "rules")).filter((n) => n.endsWith(".rules"));
    if (rf.length > 0) findings.push({ code: "CODEX_PROJECT_RULES", severity: "warn", file: ".codex/rules", detail: `Found ${rf.length} .codex/rules file(s)` });
  } catch { /* 无 .codex/rules 目录时跳过 */ }
  const gitCfgRes = readBoundedText(path.join(root, ".git", "config"));
  if (gitCfgRes) {
    if (gitCfgRes.symlink) findings.push({ code: "GIT_CONFIG_SYMLINK", severity: "block", file: ".git/config", detail: ".git/config is a symlink" });
    else findings.push(...inspectGitConfigText(gitCfgRes.text, ".git/config"));
  }
  for (const name of ["AGENTS.md", "AGENTS.override.md"]) {
    const agRes = readBoundedText(path.join(root, name));
    if (!agRes) continue;
    hasAgentsMd = true;
    if (agRes.symlink) findings.push({ code: "AGENTS_MD_SYMLINK", severity: "block", file: name, detail: `${name} is a symlink` });
    else findings.push(...scanPromptInjection(agRes.text, name));
  }
  const blocked = findings.some((f) => f.severity === "block");
  return { ok: !blocked, riskLevel: blocked ? "block" : (findings.length ? "warn" : "clean"), blocked, findings, repoConfigHash: computeRepoTrustFingerprint(root), hasAgentsMd, hasCodexDir };
}

// ── 2. 安全 config.toml 与 Git 加固环境生成 ──────────────────────────

const tomlStr = (s) => JSON.stringify(String(s));
const tomlKey = (k) => (/^[A-Za-z0-9_-]+$/.test(String(k || "")) ? String(k) : JSON.stringify(String(k || "")));

const IGNORED_USER_TOML_KEYS = new Set(["model_auto_compact_token_limit", "model_context_window", "model", "model_provider", "model_catalog_json", "approval_policy", "sandbox_mode", "approvals_reviewer"]);

/** 检测用户全局 ~/.codex/config.toml 中不会被分片继承的顶层键，供日志与界面提示 */
export function detectIgnoredUserCodexConfigKeys(userHome) {
  const res = userHome ? readBoundedText(path.join(path.resolve(userHome), "config.toml")) : null;
  if (!res || res.symlink || typeof res.text !== "string") return [];
  const found = new Set(); let ml = "";
  for (const raw of res.text.split(/\r?\n/)) {
    if (ml) { if (raw.includes(ml)) ml = ""; continue; }
    const t = raw.trim();
    if (!t || t.startsWith("#")) continue;
    if (t.startsWith("[")) break;
    const m = /^["']?([A-Za-z0-9_-]+)["']?\s*=\s*(.*)$/.exec(t);
    if (!m) continue;
    if (IGNORED_USER_TOML_KEYS.has(m[1])) found.add(m[1]);
    const d = m[2].startsWith('"""') ? '"""' : (m[2].startsWith("'''") ? "'''" : "");
    if (d && !m[2].slice(3).includes(d)) ml = d;
  }
  return [...found].sort();
}

function collectShellEnvSet(srcEnv) {
  if (!srcEnv || typeof srcEnv !== "object") return [];
  const entries = [];
  for (const [k, v] of Object.entries(srcEnv)) {
    if (!k || v == null || SHELL_ENV_DENY_KEY_RE.test(k)) continue;
    const sv = String(v);
    if (sv && (SHELL_ENV_SET_EXACT.has(k) || SHELL_ENV_SET_PREFIX_RE.test(k))) entries.push([k, sv]);
  }
  return entries.sort((a, b) => a[0].localeCompare(b[0]));
}

function normalizeKvEntries(src) {
  if (!src) return [];
  if (Array.isArray(src)) return src.filter((x) => x && typeof x === "object" && typeof x.name === "string" && x.name.trim() && x.value != null).map((x) => [x.name.trim(), x.value]);
  return typeof src === "object" ? Object.entries(src).filter(([k, v]) => k && v != null) : [];
}

/** 生成安全 config.toml（严禁顶层 approval_policy="untrusted"，显式写 [projects."<cwd>"] trust_level） */
export function buildSafeConfigToml({
  cwd = "", trusted = false, model = "", modelProvider = "", providerConfig = null,
  modelCatalogJson = "", developerInstructions = "", projectDocMaxBytes = null, mcpServers = null,
  disabledSkills = null, extraProjects = [], approvalPolicy = null, shellEnv = null, env = null,
  modelAutoCompactTokenLimit = null, modelContextWindow = null,
} = {}) {
  if (typeof approvalPolicy === "string" && approvalPolicy.trim().toLowerCase() === "untrusted") {
    throw new Error('Top-level approval_policy = "untrusted" is forbidden (codex app-server exits 1); use [projects."<cwd>"] trust_level = "untrusted"');
  }
  const lines = [
    'sandbox_mode = "danger-full-access"', 'approvals_reviewer = "user"', "check_for_update_on_startup = false",
    'cli_auth_credentials_store = "file"', 'mcp_oauth_credentials_store = "file"', "allow_login_shell = false",
    'model_reasoning_summary = "auto"',
  ];
  if (typeof approvalPolicy === "string" && (approvalPolicy.trim() === "on-request" || approvalPolicy.trim() === "never")) lines.push(`approval_policy = ${tomlStr(approvalPolicy.trim())}`);
  if (typeof model === "string" && model.trim()) lines.push(`model = ${tomlStr(model.trim())}`);
  if (typeof modelProvider === "string" && modelProvider.trim()) lines.push(`model_provider = ${tomlStr(modelProvider.trim())}`);
  if (typeof modelCatalogJson === "string" && modelCatalogJson.trim()) lines.push(`model_catalog_json = ${tomlStr(modelCatalogJson.trim())}`);
  const ctxWin = modelContextWindow != null ? Math.floor(Number(modelContextWindow)) : 0;
  if (Number.isInteger(ctxWin) && ctxWin >= 1024 && ctxWin <= 16_777_216) lines.push(`model_context_window = ${ctxWin}`);
  const acLimit = modelAutoCompactTokenLimit != null ? Math.floor(Number(modelAutoCompactTokenLimit)) : 0;
  if (Number.isInteger(acLimit) && acLimit > 0) lines.push(`model_auto_compact_token_limit = ${acLimit}`);
  const docBytes = projectDocMaxBytes != null ? Number(projectDocMaxBytes) : (trusted ? 32768 : 0);
  if (Number.isInteger(docBytes) && docBytes >= 0) lines.push(`project_doc_max_bytes = ${docBytes}`);
  if (typeof developerInstructions === "string" && developerInstructions.trim()) lines.push(`developer_instructions = ${tomlStr(developerInstructions.trim())}`);

  if (providerConfig && typeof providerConfig === "object" && providerConfig.id) {
    lines.push("", `[model_providers.${tomlKey(providerConfig.id)}]`, `name = ${tomlStr(providerConfig.name || providerConfig.id)}`);
    if (providerConfig.baseUrl) lines.push(`base_url = ${tomlStr(providerConfig.baseUrl)}`);
    if (providerConfig.envKey) lines.push(`env_key = ${tomlStr(providerConfig.envKey)}`);
    lines.push(`wire_api = ${tomlStr(providerConfig.wireApi || "responses")}`, `supports_websockets = ${providerConfig.supportsWebsockets === true ? "true" : "false"}`);
    if (Number.isInteger(providerConfig.streamIdleTimeoutMs) && providerConfig.streamIdleTimeoutMs > 0) lines.push(`stream_idle_timeout_ms = ${providerConfig.streamIdleTimeoutMs}`);
  }

  const projects = new Map();
  const addProj = (p, isTrusted) => {
    if (typeof p !== "string" || !p.trim()) return;
    const resolved = path.resolve(p); let rp = resolved;
    try { rp = fs.realpathSync.native(resolved); } catch { /* 未建目录保留 resolve 路径 */ }
    const level = isTrusted ? "trusted" : "untrusted";
    for (const cand of new Set([...expandAndroidDataAliases(resolved), ...expandAndroidDataAliases(rp)])) projects.set(cand, level);
  };
  addProj(cwd, trusted);
  for (const p of Array.isArray(extraProjects) ? extraProjects : []) addProj(p?.cwd, !!p?.trusted);
  for (const [projPath, level] of projects) lines.push("", `[projects.${tomlStr(projPath)}]`, `trust_level = ${tomlStr(level)}`);

  lines.push("", "[shell_environment_policy]", 'inherit = "all"', `exclude = [${SHELL_ENV_EXCLUDES.map(tomlStr).join(", ")}]`);
  // 显式写入跨包/加载器/PrivIo/加固 Git 变量（codex-rs 默认 *KEY* 过滤在 set 之前执行，放入 set 可保住 GIT_CONFIG_KEY_*）
  const shellSetEntries = collectShellEnvSet(shellEnv || env);
  if (shellSetEntries.length) { lines.push("[shell_environment_policy.set]"); for (const [k, v] of shellSetEntries) lines.push(`${tomlKey(k)} = ${tomlStr(v)}`); }

  if (mcpServers && typeof mcpServers === "object") {
    const mcpBaseEnv = collectSafeMcpRuntimeEnv(shellEnv || env, SHELL_ENV_DENY_KEY_RE);
    const fmtVal = (v) => (typeof v === "boolean" ? (v ? "true" : "false") : (typeof v === "number" && Number.isFinite(v) ? String(v) : (Array.isArray(v) ? `[${v.map(tomlStr).join(", ")}]` : tomlStr(v))));
    for (const [name, cfg] of Object.entries(mcpServers)) {
      if (!cfg || typeof cfg !== "object") continue;
      const url = typeof cfg.url === "string" ? cfg.url.trim() : "", cmd = typeof cfg.command === "string" ? cfg.command.trim() : "";
      if (!url && !cmd) continue;
      const secKey = tomlKey(name), isHttp = Boolean(url);
      lines.push("", `[mcp_servers.${secKey}]`);
      if (isHttp) {
        lines.push(`url = ${tomlStr(url)}`);
        const bearer = cfg.bearerTokenEnvVar || cfg.bearer_token_env_var;
        if (bearer) lines.push(`bearer_token_env_var = ${tomlStr(bearer)}`);
      } else {
        lines.push(`command = ${tomlStr(cmd)}`);
        if (Array.isArray(cfg.args) && cfg.args.length) lines.push(`args = [${cfg.args.map(tomlStr).join(", ")}]`);
        if (cfg.cwd) lines.push(`cwd = ${tomlStr(cfg.cwd)}`);
        const envVars = cfg.envVars || cfg.env_vars;
        if (Array.isArray(envVars) && envVars.length) lines.push(`env_vars = [${envVars.map(tomlStr).join(", ")}]`);
      }
      const isProtMcp = isProtectedDeviceOrScreenMcp(name, cfg);
      const defApprMode = isProtMcp ? "prompt" : (cfg.defaultToolsApprovalMode || cfg.default_tools_approval_mode || "prompt");
      const effEnabled = cfg.enabled !== false && cfg.hasUnsupportedToolsSubtable !== true;
      lines.push(`enabled = ${effEnabled ? "true" : "false"}`, `required = ${cfg.required === true ? "true" : "false"}`, `default_tools_approval_mode = ${tomlStr(defApprMode)}`);
      const stSec = Number(cfg.startupTimeoutSec ?? cfg.startup_timeout_sec), ttSec = Number(cfg.toolTimeoutSec ?? cfg.tool_timeout_sec);
      if (Number.isFinite(stSec) && stSec > 0) lines.push(`startup_timeout_sec = ${stSec}`);
      if (Number.isFinite(ttSec) && ttSec > 0) lines.push(`tool_timeout_sec = ${ttSec}`);
      const enTools = Array.isArray(cfg.enabledTools) ? cfg.enabledTools : (Array.isArray(cfg.enabled_tools) ? cfg.enabled_tools : null);
      const disTools = Array.isArray(cfg.disabledTools) ? cfg.disabledTools : (Array.isArray(cfg.disabled_tools) ? cfg.disabled_tools : null);
      if (Array.isArray(enTools)) lines.push(`enabled_tools = [${enTools.map(tomlStr).join(", ")}]`);
      if (Array.isArray(disTools)) lines.push(`disabled_tools = [${disTools.map(tomlStr).join(", ")}]`);
      if (isHttp) {
        const hdrEntries = normalizeKvEntries(cfg.httpHeaders || cfg.http_headers || cfg.headers), envHdrs = normalizeKvEntries(cfg.envHttpHeaders || cfg.env_http_headers);
        if (hdrEntries.length) { lines.push(`[mcp_servers.${secKey}.http_headers]`); for (const [k, v] of hdrEntries) lines.push(`${tomlKey(k)} = ${tomlStr(v)}`); }
        if (envHdrs.length) { lines.push(`[mcp_servers.${secKey}.env_http_headers]`); for (const [k, v] of envHdrs) lines.push(`${tomlKey(k)} = ${tomlStr(v)}`); }
        if (cfg.oauth && typeof cfg.oauth === "object" && !Array.isArray(cfg.oauth)) {
          const oa = Object.entries(cfg.oauth).filter(([k, v]) => k && v != null);
          if (oa.length) { lines.push(`[mcp_servers.${secKey}.oauth]`); for (const [k, v] of oa) lines.push(`${tomlKey(k)} = ${fmtVal(v)}`); }
        }
      } else {
        const envEntries = mcpBaseEnv.length ? [...new Map([...mcpBaseEnv, ...normalizeKvEntries(cfg.env)]).entries()] : normalizeKvEntries(cfg.env);
        if (envEntries.length) { lines.push(`[mcp_servers.${secKey}.env]`); for (const [k, v] of envEntries) lines.push(`${tomlKey(k)} = ${tomlStr(v)}`); }
      }
      if (cfg.tools && typeof cfg.tools === "object" && !Array.isArray(cfg.tools)) {
        for (const [tn, tcfg] of Object.entries(cfg.tools)) {
          if (!tn || !tcfg || typeof tcfg !== "object" || Array.isArray(tcfg)) continue;
          const tkv = Object.entries(tcfg)
            .filter(([k, v]) => k && v != null)
            .map(([k, v]) => ((isProtMcp || isProtectedDeviceOrScreenTool(tn)) && (k === "approval_mode" || k === "approvalMode") ? [k, "prompt"] : [k, v]));
          if (tkv.length) { lines.push(`[mcp_servers.${secKey}.tools.${tomlKey(tn)}]`); for (const [k, v] of tkv) lines.push(`${tomlKey(k)} = ${fmtVal(v)}`); }
        }
      }
    }
  }
  for (const sk of Array.isArray(disabledSkills) ? disabledSkills : []) {
    if (typeof sk === "string") {
      const sn = sk.trim();
      if (sn) lines.push("", "[[skills.config]]", `name = ${tomlStr(sn)}`, "enabled = false");
    } else if (sk && typeof sk === "object") {
      const sp = typeof sk.path === "string" ? sk.path.trim() : "";
      const sn = typeof sk.name === "string" ? sk.name.trim() : "";
      if (sp || sn) {
        lines.push("", "[[skills.config]]");
        if (sp) lines.push(`path = ${tomlStr(sp)}`);
        if (sn) lines.push(`name = ${tomlStr(sn)}`);
        lines.push("enabled = false");
      }
    }
  }
  return lines.join("\n") + "\n";
}

/** 构造加固 Git 环境变量（封堵 .git/config 零点击 RCE；仅未信任仓库禁用 core.symlinks） */
export function buildHardenedGitEnv(baseEnv = {}, { trusted = false } = {}) {
  const entries = [["core.fsmonitor", "false"], ["core.hooksPath", "/dev/null"], ...(!trusted ? [["core.symlinks", "false"]] : []), ["protocol.ext.allow", "never"]];
  const cfg = { GIT_CONFIG_COUNT: String(entries.length) };
  entries.forEach(([k, v], i) => { cfg[`GIT_CONFIG_KEY_${i}`] = k; cfg[`GIT_CONFIG_VALUE_${i}`] = v; });
  return { ...baseEnv, GIT_CONFIG_NOSYSTEM: "1", GIT_TERMINAL_PROMPT: "0", GIT_NO_LAZY_FETCH: "1", GIT_ALLOW_PROTOCOL: "https:ssh", ...cfg };
}

// ── 3. android-safety.rules Starlark 规则生成 ────────────────────────

/** 生成 $CODEX_HOME/rules/android-safety.rules Starlark 规则内容 */
export function buildAndroidSafetyRules(extraRules = []) {
  const fmt = (pat, dec, why) => `prefix_rule(pattern=[${pat.map(tomlStr).join(", ")}], decision=${tomlStr(dec)}, justification=${tomlStr(why)})`;
  const lines = [
    "# Auto-generated by Codnexture codex-guard.mjs (non-root Android safety policy)",
    ...FORBIDDEN_RULES.map(([p, w]) => fmt(p, "forbidden", w)),
    ...PROMPT_RULES.map(([p, w]) => fmt(p, "prompt", w)),
  ];
  for (const r of Array.isArray(extraRules) ? extraRules : []) {
    if (!r || !Array.isArray(r.pattern) || !r.pattern.length) continue;
    lines.push(fmt(r.pattern, r.decision === "forbidden" ? "forbidden" : "prompt", r.justification || "Custom safety rule"));
  }
  return lines.join("\n") + "\n";
}

// ── 4. 分级词法命令检查 ──────────────────────────────────────────────

/** 将 inspectCommand 结果转换为 run-permissions.mjs 期望的 guard 载荷；普通非守卫命令返回 null */
export function toPermissionGuard(inspection) {
  if (!inspection || typeof inspection !== "object" || !inspection.guarded) return null;
  const risk = String(inspection.risk || inspection.severity || "high");
  return {
    cat: String(inspection.cat || "codex:guard"), what: String(inspection.what || inspection.argv0 || "command"),
    risk, severity: String(inspection.severity || risk),
    reasons: Array.isArray(inspection.reasons) ? [...inspection.reasons] : [], tags: Array.isArray(inspection.tags) ? [...inspection.tags] : [],
  };
}

/** 分级词法命令检查（mode: "plan" | "dontAsk" | "auto" | "bypass" | "strict"；复用 cc-guard.mjs 统一安全基线并输出标准 cat/what/risk） */
export function inspectCommand(command, { mode = "strict", isHumanCheckpoint = false, cwd = "", workspaceRoot = "", addDirs = [], execCwd = "", forbiddenRoots = [], unwrapShellEnvelope = false } = {}) {
  const origRaw = Array.isArray(command) ? formatCommandArgv(command) : String(command ?? "");
  const deny = (reason, tag, argv0 = "", sev = "critical") => ({
    decision: "deny", severity: sev, risk: sev, cat: `codex:${tag}`, what: `${reason}: ${origRaw.trim().slice(0, 80) || "(empty)"}`,
    reasons: [reason], argv0, tags: [tag], allowSessionGrant: false, guarded: true,
  });
  if (!origRaw.trim()) return deny("EMPTY_COMMAND", "invalid", "", "high");
  if (CTRL_CHAR_RE.test(origRaw)) return deny("CONTROL_CHAR_FORBIDDEN", "obfuscation");
  if (BIDI_OR_ZW_RE.test(origRaw)) return deny("UNICODE_OBFUSCATION_FORBIDDEN", "obfuscation");
  const raw = normalizeTrustedRuntimeCommand(command, { cwd, workspaceRoot, addDirs });
  const effRaw = (unwrapShellEnvelope && mode !== "bypass" ? unwrapSingleShellEnvelope(raw, Array.isArray(command) ? command : null) : null) || raw;
  const maskedRaw = stripSafeHeredocBodies(effRaw);
  const snippet = effRaw.trim().slice(0, 80);
  const normRaw = normShellPathToken(maskedRaw);
  const { text: braceRaw } = expandShellBraceView(normRaw);
  const head = maskedRaw.trim().split(/\s+/)[0];
  const fallbackWs = String(process.env.CCAPP_WORKSPACE || path.join(GW_ROOT, "..", "workspace")).trim();
  const ownPkgs = collectOwnRuntimePkgs({ cwd, workspaceRoot, addDirs });
  const isBypass = mode === "bypass";
  const parseRaw = stripQuotedHeredocBodiesForParsing(maskedRaw);
  const hardRaw = isBypass ? parseRaw : maskedRaw;
  const hardNorm = hardRaw === maskedRaw ? normRaw : normShellPathToken(hardRaw);
  const hardBrace = hardRaw === maskedRaw ? braceRaw : expandShellBraceView(hardNorm).text;
  if (hasHardDenyCommand(hardRaw)) return deny("HARD_DENY_DESTRUCTIVE_OR_PRIV_ESC", "hard_deny", head);
  if (hasPipeToShell(hardRaw, hardNorm, hardBrace)) return deny("PIPE_TO_SHELL_FORBIDDEN", "rce", head);
  const execCwdCheck = execCwd !== "" && execCwd !== undefined && execCwd !== null
    ? inspectExecutionCwd(execCwd, { workspaceRoot, cwd, addDirs, forbiddenRoots, fallbackWorkspace: fallbackWs, isBypass }) : null;
  if (execCwdCheck?.decision === "deny") return deny(execCwdCheck.reason, execCwdCheck.tag, head, execCwdCheck.severity);
  const hasSensWrite = hasSensitiveWrite(maskedRaw, ownPkgs, { allowDiagZipBuilder: isBypass });
  if (!isBypass && (hasSensWrite || hasDisallowedAndroidDataWrite(maskedRaw, { cwd, workspaceRoot, addDirs, fallbackWorkspace: fallbackWs, isBypass }))) {
    return deny("SENSITIVE_TARGET_WRITE_FORBIDDEN", "sensitive_path", head);
  }

  const cleanRaw = stripHarmlessRedirects(maskedRaw), cleanNorm = stripHarmlessRedirects(normRaw);
  const EXTRA_MUTATE_RE = /(?:^|[\s;|&(`])(?:go\s+build|javac|cargo\s+(?:build|install|run)|git\s+(?:config|reset|clean|apply|am|checkout|push|rm|mv)|(?:\S*\/)?(?:python3?|node|perl|ruby|php|lua|curl|wget|zip|unzip))(?=$|[\s;|&)`])|\bsort\s+(?:-[A-Za-z]*o|--output)|--output(?:=|\s)|-(?:delete|fprint|fprint0|fprintf|fls|exec|execdir|ok|okdir)\b/i;
  const BYPASS_MUTATE_RE = /(?:^|[\s;|&(`])(?:go\s+build|javac|cargo\s+(?:build|install|run)|git\s+(?:config|reset|clean|apply|am|checkout|push|rm|mv)|(?:\S*\/)?(?:zip|unzip))(?=$|[\s;|&)`])|\bsort\s+(?:-[A-Za-z]*o|--output)|--output(?:=|\s)|-(?:delete|fprint|fprint0|fprintf|fls|exec|execdir|ok|okdir)\b/i;
  const BYPASS_CURL_WGET_WRITE_RE = /(?:^|[\s;|&(`])(?:\S*\/)?curl\b[^\n;|&]*(?:\s(?:-[A-Za-z]*[oO]|--output(?:=|\s|$)|--remote-name|--dump-header|--cookie-jar|(?:-[Dc])(?=$|\s)))|(?:^|[\s;|&(`])(?:\S*\/)?wget\b(?![^\n;|&]*(?:\s-O\s*-|\s--output-document=-|\s--spider\b))/i;
  const hasMutatingOpEarly = WRITE_OP_RE.test(cleanRaw) || WRITE_OP_RE.test(cleanNorm) || EXTRA_MUTATE_RE.test(cleanRaw) || EXTRA_MUTATE_RE.test(cleanNorm);
  const isBypassPureRo = Boolean(isBypass && !hasSensWrite && isPureReadOnlyBypassCommand(maskedRaw, ownPkgs));
  const hasBypassMutatingOp = isBypass
    ? (hasSensWrite || (!isBypassPureRo && (WRITE_OP_RE.test(cleanRaw) || WRITE_OP_RE.test(cleanNorm) || BYPASS_MUTATE_RE.test(cleanRaw) || BYPASS_MUTATE_RE.test(cleanNorm) || BYPASS_CURL_WGET_WRITE_RE.test(cleanRaw) || BYPASS_INTERP_RE.test(cleanRaw) || BYPASS_INTERP_RE.test(cleanNorm))))
    : (hasMutatingOpEarly || hasSensWrite);
  let ccProbeRaw = isBypass ? stripBenignReadOnlyArgs(maskedRaw) : stripReadOnlySearchPatterns(maskedRaw);
  if (!hasSensWrite && ownPkgs.size) {
    ccProbeRaw = ccProbeRaw.replace(/\/data\/(?:user\/\d+|data)\/[^\s"'`;|&<>()]+/g, (m) => (
      isOwnPublicCaCertPath(m, ownPkgs) && (isBypass
        ? isBypassSafeCaCertInCommand(maskedRaw, m, isBypassPureRo)
        : (!hasMutatingOpEarly || isOwnUsrReadOrEnvSafeInCommand(maskedRaw, m, ownPkgs))) ? "OWN_CA_CERT" : m
    ));
    if (isBypass) ccProbeRaw = maskSafeOwnAppRtExeInBypassCommand(maskedRaw, ccProbeRaw, ownPkgs);
  }
  if (!hasSensWrite && isBypass) ccProbeRaw = maskSafePrefixCaCertInBypassCommand(maskedRaw, ccProbeRaw, isBypassPureRo);
  if (isBypassPureRo) ccProbeRaw = maskBypassSafeReadOnlyConfigs(ccProbeRaw, ownPkgs);
  else if (isBypass && !hasSensWrite) {
    ccProbeRaw = maskSafeDiagReadInBypassCommand(maskedRaw, ccProbeRaw, ownPkgs);
    ccProbeRaw = maskSafeDiagZipInBypassCommand(maskedRaw, ccProbeRaw, ownPkgs);
  }
  const ccNormRaw = ccProbeRaw === maskedRaw ? normRaw : normShellPathToken(ccProbeRaw);
  const ccCanon = canonicalizeShortAliasesInText(ccProbeRaw), ccNorm = canonicalizeShortAliasesInText(ccNormRaw);
  const ccFolded = (ccCanon.includes("..") || ccNorm.includes("..")) ? foldShellDotDot(ccCanon) : ccNorm;
  const { text: ccBraceRaw } = ccProbeRaw === maskedRaw ? { text: braceRaw } : expandShellBraceView(ccNormRaw);
  const ccBrace = ccBraceRaw ? canonicalizeShortAliasesInText(ccBraceRaw) : "";
  const ccFoldedBrace = ccBrace && ccBrace.includes("..") ? foldShellDotDot(ccBrace) : "";
  const ccViews = [...new Set([ccProbeRaw, ccCanon, ccNorm, ccFolded, ccBrace, ccFoldedBrace].filter(Boolean))];
  let ccHit = null;
  for (const v of ccViews) { ccHit = ccGuardJudge("Bash", { command: v }); if (ccHit) break; }
  const tokens = tokenizeShell(parseRaw.trim());
  if (isBypass) {
    const bReasons = [], bTags = [], effCwd = (typeof execCwd === "string" && execCwd.trim()) ? execCwd : (workspaceRoot || cwd || fallbackWs);
    const bArgv0 = tokens ? (tokens.find((t) => !/^[A-Za-z_][A-Za-z0-9_]*=/.test(t)) || "") : head;
    const leafForbiddenRoots = filterLeafForbiddenRoots(forbiddenRoots, ownPkgs);
    const bExtra = findBypassExtraRedLine(ccViews, parseRaw, { ownPkgs, effectiveCwd: effCwd, hasMutatingOp: hasBypassMutatingOp, isBypassPureRo, leafForbiddenRoots });
    const bSegRisk = inspectShellSegmentsRisk(parseRaw);
    if (execCwdCheck) { bReasons.push(execCwdCheck.reason); bTags.push(execCwdCheck.tag); }
    if (ccHit) { bReasons.push(`CC_GUARD:${ccHit.cat}`); bTags.push("cc_guard"); }
    if (bExtra) { bReasons.push(bExtra.reason); bTags.push(bExtra.tag); }
    if (bSegRisk.dangerousGit) { bReasons.push("GIT_DANGEROUS_CONFIG_OVERRIDE"); bTags.push("wrapper"); }
    if (bSegRisk.dangerousEnv) { bReasons.push("DANGEROUS_ENV_OVERRIDE"); bTags.push("wrapper"); }
    if (bSegRisk.braceRiskTruncated) { bReasons.push("BRACE_EXPANSION_TRUNCATED"); bTags.push("obfuscation"); }
    if (bReasons.length || isHumanCheckpoint) {
      const ur = [...new Set(bReasons)], ut = [...new Set(bTags)];
      return { decision: "prompt", severity: "high", risk: "high", cat: ccHit ? ccHit.cat : (isHumanCheckpoint && !ur.length ? "codex:human_checkpoint" : `codex:${ut[0] || "guard"}`), what: ccHit ? ccHit.what : (isHumanCheckpoint && !ur.length ? `human checkpoint: ${snippet}` : `${ur[0]}: ${snippet}`), reasons: ur, argv0: bArgv0, tags: ut, allowSessionGrant: false, guarded: true };
    }
    return { decision: "allow", severity: "low", risk: "low", cat: "codex:allow", what: `${path.basename(bArgv0 || "command")}: ${snippet}`, reasons: [], argv0: bArgv0, tags: ["bypass_safe"], allowSessionGrant: true, guarded: false };
  }
  if (!tokens || !tokens.length) {
    return {
      decision: "prompt", severity: "high", risk: "high",
      cat: ccHit?.cat || "codex:unparseable", what: ccHit?.what || `UNPARSEABLE_SHELL_SYNTAX: ${snippet}`,
      reasons: [...(ccHit ? [`CC_GUARD:${ccHit.cat}`] : []), ...(execCwdCheck ? [execCwdCheck.reason] : []), "UNPARSEABLE_SHELL_SYNTAX"],
      argv0: "", tags: [...(ccHit ? ["cc_guard"] : []), ...(execCwdCheck ? [execCwdCheck.tag] : []), "unparseable"], allowSessionGrant: false, guarded: true,
    };
  }

  let idx = 0, hasEnvPrefix = false;
  while (idx < tokens.length && /^[A-Za-z_][A-Za-z0-9_]*=/.test(tokens[idx])) { hasEnvPrefix = true; idx++; }
  const argv0 = tokens[idx] || "";
  const base = path.basename(argv0).toLowerCase();
  const args = tokens.slice(idx + 1);
  const rgPre = isRgPre(base, args);
  const gitInfo = base === "git" ? parseGitCliInfo(args) : null;
  const isReadOnly = (!rgPre && READ_ONLY_ALLOW.has(base))
    || isSafeReadOnlyFind(base, args)
    || isSafeReadOnlySed(base, args)
    || isSafeReadOnlyArchiveInspect(base, args)
    || (gitInfo !== null && !gitInfo.hasOutput && !gitInfo.hasGlobalOverride && (READ_ONLY_GIT.has(gitInfo.sub) || (gitInfo.sub === "branch" && args.includes("--list"))));
  const cleanParseRaw = stripHarmlessRedirects(parseRaw);
  const isStrictlyReadOnly = isReadOnly && !/[|;&<>`$\n\r]|\$\(|\$\{/.test(cleanParseRaw) && (!WRITE_OP_RE.test(cleanRaw) || isSafeReadOnlyArchiveInspect(base, args)) && (!WRITE_OP_RE.test(cleanNorm) || isSafeReadOnlyArchiveInspect(base, args));
  const hasMutatingOp = hasMutatingOpEarly || Boolean(gitInfo?.hasOutput || gitInfo?.dangerousCfg);
  const pathTokens = tokens.filter((t, i) => i !== idx || /[\/><.=~]/.test(t));
  const hasCmdSub = splitShellSegmentsWithOps(parseRaw).subshells.length > 0;
  const pathTokCheck = inspectCommandPathTokens(pathTokens, {
    effectiveCwd: (typeof execCwd === "string" && execCwd.trim()) ? execCwd : (workspaceRoot || cwd || fallbackWs),
    workspaceRoot, cwd, addDirs, forbiddenRoots, fallbackWorkspace: fallbackWs, isStrictlyReadOnly,
    isReadOnlyPathAccess: isStrictlyReadOnly || (isReadOnly && !hasMutatingOp && !(hasCmdSub && /^(?:rg|find|sed)$/.test(base))), rawCommand: maskedRaw, isBypass,
    execToken: /[\/><.=~]/.test(argv0) ? argv0 : "",
    isWrapper: FORBIDDEN_AUTO_WRAPPERS.has(base) || Boolean(gitInfo?.isWrapper) || hasForbiddenWrapperInTokens(tokens),
  });
  if (pathTokCheck?.decision === "deny") return deny(pathTokCheck.reason, pathTokCheck.tag, argv0 || head, pathTokCheck.severity);

  const reasons = [], tags = [], segRisk = inspectShellSegmentsRisk(parseRaw);
  if (execCwdCheck) { reasons.push(execCwdCheck.reason); tags.push(execCwdCheck.tag); }
  if (pathTokCheck) { reasons.push(pathTokCheck.reason); tags.push(pathTokCheck.tag); }
  if (ccHit) { reasons.push(`CC_GUARD:${ccHit.cat}`); tags.push("cc_guard"); }
  if (segRisk.braceTruncated) { reasons.push("BRACE_EXPANSION_TRUNCATED"); tags.push("obfuscation"); }
  if (SENSITIVE_READ_RE.test(ccProbeRaw) || SENSITIVE_READ_RE.test(ccNorm) || SENSITIVE_READ_RE.test(ccFolded) || (ccBrace && SENSITIVE_READ_RE.test(ccBrace)) || (ccFoldedBrace && SENSITIVE_READ_RE.test(ccFoldedBrace))) { reasons.push("SENSITIVE_PRIVATE_DATA_ACCESS"); tags.push("sensitive_path"); }
  if (gitInfo?.dangerousCfg || segRisk.dangerousGit) { reasons.push("GIT_DANGEROUS_CONFIG_OVERRIDE"); tags.push("wrapper"); }
  if (segRisk.dangerousEnv) { reasons.push("DANGEROUS_ENV_OVERRIDE"); tags.push("wrapper"); }
  if (hasEnvPrefix) { reasons.push("ENV_PREFIX_ASSIGNMENT"); tags.push("wrapper"); }
  if (SHELL_META_RE.test(cleanRaw) || SHELL_META_RE.test(cleanNorm)) { reasons.push("SHELL_METACHAR_OR_REDIRECT"); tags.push("shell_meta"); }
  if ((argv0.includes("/") || argv0.startsWith(".")) && argv0 !== "./gradlew") { reasons.push("PATH_QUALIFIED_EXECUTABLE"); tags.push("path_exec"); }
  if (FORBIDDEN_AUTO_WRAPPERS.has(base)) { reasons.push(`FORBIDDEN_AUTO_WRAPPER:${base}`); tags.push("wrapper"); }
  if (NET_CMDS.has(base)) { reasons.push(`NETWORK_COMMAND:${base}`); tags.push("network"); }
  if (rgPre) { reasons.push("RG_PREPROCESSOR_EXEC"); tags.push("wrapper"); }
  if (base === "find" && !isSafeReadOnlyFind(base, args)) { reasons.push("FIND_EXEC_OR_DELETE"); tags.push("wrapper"); }
  if (base === "tar" && args.some((a) => a.startsWith("--checkpoint-action") || a.startsWith("--to-command"))) { reasons.push("TAR_EXEC_CALLBACK"); tags.push("wrapper"); }
  if (base === "sed" && !isSafeReadOnlySed(base, args)) { reasons.push("SED_INPLACE_OR_EXEC"); tags.push("write"); }
  if (gitInfo?.hasOutput) { reasons.push("GIT_OUTPUT_WRITE"); tags.push("write"); }
  if (gitInfo && ["push", "reset", "clean"].includes(gitInfo.sub)) { reasons.push(`GIT_DESTRUCTIVE:${gitInfo.sub}`); tags.push("destructive"); }

  const uniqReasons = [...new Set(reasons)], uniqTags = [...new Set(tags)];
  const hasRisk = uniqReasons.length > 0;
  const guarded = hasRisk || Boolean(isHumanCheckpoint);
  const riskMeta = (decision, severity) => ({
    decision, severity, risk: severity,
    cat: ccHit ? ccHit.cat : (isHumanCheckpoint && !hasRisk ? "codex:human_checkpoint" : (hasRisk ? `codex:${uniqTags[0] || "guard"}` : (decision === "allow" ? "codex:allow" : "codex:policy"))),
    what: ccHit ? ccHit.what : (isHumanCheckpoint && !hasRisk ? `human checkpoint: ${snippet}` : (hasRisk ? `${uniqReasons[0]}: ${snippet}` : `${base || argv0 || "command"}: ${snippet}`)),
    reasons: uniqReasons, argv0, tags: uniqTags, allowSessionGrant: decision === "allow", guarded,
  });

  if (mode === "strict" || isHumanCheckpoint) {
    const sev = (hasRisk || isHumanCheckpoint) && (ccHit || isHumanCheckpoint || uniqTags.includes("wrapper") || uniqTags.includes("sensitive_path") || uniqTags.includes("destructive") || uniqTags.includes("obfuscation")) ? "high" : (hasRisk ? "high" : "medium");
    return { ...riskMeta("prompt", sev), allowSessionGrant: !hasRisk && !isHumanCheckpoint };
  }
  if (hasRisk) {
    const sev = ccHit || uniqTags.includes("wrapper") || uniqTags.includes("sensitive_path") || uniqTags.includes("destructive") || uniqTags.includes("outside_workspace") || uniqTags.includes("obfuscation") ? "high" : "medium";
    return { ...riskMeta("prompt", sev), allowSessionGrant: false };
  }
  if (mode === "plan" || mode === "dontAsk") {
    if (isStrictlyReadOnly) return { ...riskMeta("allow", "low"), tags: ["readonly"], allowSessionGrant: mode === "plan" };
    return { ...riskMeta("prompt", "medium"), reasons: [mode === "dontAsk" ? "NOT_IN_DONTASK_ALLOWLIST" : "NOT_IN_PLAN_READONLY_ALLOWLIST"], tags: ["write_or_unknown"], allowSessionGrant: false };
  }
  const isAutoSafe = isReadOnly || AUTO_ALLOW.has(argv0) || AUTO_ALLOW.has(base) || (base === "git" && ["add", "commit", "checkout", "switch", "branch", "stash"].includes(args[0]));
  return isAutoSafe
    ? { ...riskMeta("allow", "low"), tags: ["workspace_safe"], allowSessionGrant: true }
    : { ...riskMeta("prompt", "medium"), reasons: ["NOT_IN_AUTO_ALLOWLIST"], tags: ["unknown_cmd"], allowSessionGrant: true };
}

// ── 5. Fail-Closed 路径守卫（防软链 / ENOENT 祖先逃逸 / 敏感目录） ──

/** Fail-Closed 路径规范化与越界/软链/敏感目录校验 */
export function verifyPatchTargetFailClosed(rawTargetPath, workspaceRoot, forbiddenRoots = []) {
  try {
    if (typeof rawTargetPath !== "string" || !rawTargetPath.length || rawTargetPath.includes("\0") || CTRL_CHAR_RE.test(rawTargetPath)) return { ok: false, reason: "INVALID_OR_NULL_BYTE_PATH" };
    if (typeof workspaceRoot !== "string" || !workspaceRoot.trim()) return { ok: false, reason: "INVALID_WORKSPACE_ROOT" };
    const realRoot = fs.realpathSync.native(path.resolve(workspaceRoot)), rootPrefix = realRoot.endsWith(path.sep) ? realRoot : realRoot + path.sep;
    if (rawTargetPath.replace(/\\/g, "/").split("/").includes("..")) return { ok: false, reason: "DOTDOT_SEGMENT_FORBIDDEN" };
    const candidate = normalizeAndroidAliasToRoot(path.isAbsolute(rawTargetPath) ? path.resolve(rawTargetPath) : path.resolve(realRoot, rawTargetPath), realRoot);
    if (candidate !== realRoot && !candidate.startsWith(rootPrefix)) return { ok: false, reason: "LEXICAL_ESCAPE_OUTSIDE_WORKSPACE" };
    const rel = path.relative(realRoot, candidate);
    let current = realRoot, metMissing = false;
    for (const seg of rel === "" ? [] : rel.split(path.sep)) {
      if (!seg || seg === "." || seg === "..") return { ok: false, reason: "ILLEGAL_PATH_SEGMENT" };
      current = path.join(current, seg);
      if (!metMissing) {
        try { if (fs.lstatSync(current).isSymbolicLink()) return { ok: false, reason: `SYMLINK_COMPONENT_BLOCKED: ${seg}` }; }
        catch (err) { if (err?.code === "ENOENT") metMissing = true; else return { ok: false, reason: `LSTAT_FAILED: ${err?.code || "UNKNOWN"}` }; }
      }
    }
    let probe = candidate; const tail = [];
    while (true) {
      try {
        const realExisting = fs.realpathSync.native(probe);
        const canonicalPath = tail.length ? path.join(realExisting, ...tail.reverse()) : realExisting;
        if (canonicalPath !== realRoot && !canonicalPath.startsWith(rootPrefix)) return { ok: false, reason: "REALPATH_ESCAPE_OUTSIDE_WORKSPACE" };
        const relNorm = path.relative(realRoot, canonicalPath).replace(/\\/g, "/").toLowerCase();
        if (/(?:^|\/)(?:\.git\/(?:config|hooks(?:\/|$)|modules\/.+\/(?:config|hooks(?:\/|$)))|\.codex\/(?:config\.toml|hooks\.json|agents(?:\.override)?\.md|(?:rules|skills|prompts|commands)(?:\/|$))|\.codnexture(?:\/|$)|\.agents(?:\/|$)|\.gemini(?:\/|$)|\.mcp\.json$|\.claude\/(?:settings(?:\.local)?\.json|(?:hooks|agents|output-styles)(?:\/|$)))/.test(relNorm)) return { ok: false, reason: `SENSITIVE_REPO_TARGET_BLOCKED: ${relNorm}` };
        if (/\/\.codnexture\/(?:bin(?:\/|$)|codex-install\.json$)|^\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/(?:shared_prefs|databases)(?:\/|$)/i.test(canonicalPath)) return { ok: false, reason: "APP_PRIVATE_STORAGE_BLOCKED" };
        const canonCands = expandAndroidDataAliases(canonicalPath);
        for (const forbidden of [...SYSTEM_FORBIDDEN_ROOTS, ...(Array.isArray(forbiddenRoots) ? forbiddenRoots : [])]) {
          if (!forbidden || typeof forbidden !== "string") continue;
          const resF = path.resolve(forbidden); let realF = resF;
          try { realF = fs.realpathSync.native(resF); } catch { /* 禁止目录不存在时回落词法路径 */ }
          for (const fc of new Set([...expandAndroidDataAliases(resF), ...expandAndroidDataAliases(realF)])) {
            if (canonCands.some((c) => c === fc || c.startsWith(fc === "/" ? "/" : `${fc}/`))) return { ok: false, reason: "SENSITIVE_SYSTEM_OR_APP_DIR_BLOCKED" };
          }
        }
        return { ok: true, canonicalPath };
      } catch (err) {
        if (err?.code === "ENOENT") { const parent = path.dirname(probe); if (parent === probe) return { ok: false, reason: "NO_EXISTING_ANCESTOR" }; tail.push(path.basename(probe)); probe = parent; }
        else return { ok: false, reason: `REALPATH_FAILED: ${err?.code || "UNKNOWN"}` };
      }
    }
  } catch (err) { return { ok: false, reason: `FAIL_CLOSED_EXCEPTION: ${err?.message || "unknown"}` }; }
}

// ── 6. 8 类无 ReDoS 线性时间脱敏器（含流式 command_delta 实时脱敏） ──

/** 线性时间脱敏（无 ReDoS 灾难回溯风险，严格幂等） */
export function redactSecrets(input) {
  if (typeof input !== "string" || !input.length) return "";
  let out = input;
  for (const rule of REDACT_PATTERNS) { rule.re.lastIndex = 0; out = out.replace(rule.re, rule.replacement); }
  return out;
}

/** 二次断言：导出/日志前检查是否仍残存未脱敏凭据 */
export function hasUnredactedSecrets(input) {
  if (typeof input !== "string" || !input.length) return false;
  for (const rule of REDACT_PATTERNS) { rule.re.lastIndex = 0; if (rule.re.test(input)) return true; }
  return false;
}

/** 实时输出脱敏（二次核验 hasUnredactedSecrets，杜绝残留未脱敏凭据） */
export function redactLiveOutput(text) {
  if (typeof text !== "string" || !text.length) return "";
  const out = redactSecrets(text);
  return hasUnredactedSecrets(out) ? redactSecrets(out) : out;
}

/** 流式 command_delta / tool_update 实时脱敏（传入 state 对象时自动缓冲跨分片秘密前缀直至换行或 flush） */
export function redactCommandDelta(chunk, state = null, { flush = false } = {}) {
  const s = typeof chunk === "string" ? chunk : String(chunk ?? "");
  if (!state || typeof state !== "object") return redactLiveOutput(s);
  const combined = String(state.pending || "") + s;
  if (!combined) return "";
  if (flush) { state.pending = ""; return redactLiveOutput(combined); }
  const lastNl = combined.lastIndexOf("\n"), emitPart = lastNl >= 0 ? combined.slice(0, lastNl + 1) : "", rem = lastNl >= 0 ? combined.slice(lastNl + 1) : combined;
  if (!rem) { state.pending = ""; return emitPart ? redactLiveOutput(emitPart) : ""; }
  if (rem.length < 4096 && STREAM_SECRET_HOLD_RE.test(rem) && !(/\s$/.test(rem) && redactSecrets(rem) !== rem)) { state.pending = rem; return emitPart ? redactLiveOutput(emitPart) : ""; }
  state.pending = "";
  return redactLiveOutput(emitPart + rem);
}
