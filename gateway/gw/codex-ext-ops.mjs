// ─────────────────────────────────────────────────────────────────────
//  codex-ext-ops.mjs —— Codex 扩展、CLI 更新、存储、对账与终端运行时实现（L2）
//
//  由 engine-codex-adapter.mjs 装配进 CODEX_ENGINE_PORTS；严禁被非引擎模块直接导入。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { execFile } from "node:child_process";
import { CFG, HERE, PREFIX, log, tz } from "./config.mjs";
import { readSmallFile } from "./saferead.mjs";
import { extIdOk, extOff, saveExtOff } from "./extoff.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { mutateCodexMcpToml, parseStdioTarget, quoteStdioArg, readCodexExtensionsSnapshot, withExtLock } from "./extension-store.mjs";
import { isEnginePortsBound, poolPort, proxyPort } from "./engine-port.mjs";
import { parseCodexMcpFromToml, readCodexLocalMeta, readCodexSkillOverrides, writeCodexSkillOverride } from "./engine-catalog.mjs";
import { activeSkillsDir } from "./skill-meta.mjs";
import { fetchCodexManifest, reconcileCodexStartup, resolveCodexGeneration, verifyCodexGeneration } from "./install-codex.mjs";
import { ensureCodexArchivedBeforePurge } from "./session-rollout.mjs";
import { discoverCodexSkills } from "./codex-ext.mjs";
import { getSharedMcpManager, reloadCodexMcpServers } from "./codex-adapter-ops.mjs";
import { PROVIDER, keyOf } from "./providers.mjs";
import { isCodexApiKey } from "./claude.mjs";
import { fetchModels } from "./models.mjs";
import { cleanupCodexProviderRuntime } from "./providers-sync.mjs";
import {
  buildUpdateFreshness, classifyUpdateErrorKind, clearVersionCache, codexManifestUrls,
  codexVersionCacheAccess, compareUpdateVersionAndDigest, isCodexLocalUsable,
  normCodexVer, recheckCodexIntegrity, shouldSkipCodexRecheck,
} from "./devside-versions.mjs";

const INSTALL_CODEX_SCRIPT = path.join(HERE, "..", "android", "assets", "scripts", "install-codex.mjs");
const CODEX_SLASH_RE = /^\/(compact|undo|plan|diff|review|mcp|skills|status|init)(?:\s+([\s\S]*))?$/i;
const badArg = (...xs) => xs.some((x) => x != null && (!x || x.length > 1024 || x.startsWith("-") || /[\x00-\x1f\x7f]/.test(x)));
const codexCfgPath = () => path.join(process.env.CODEX_HOME || path.join(CFG.home, ".codex"), "config.toml");
const headerNames = (d) => (d?.headers && typeof d.headers === "object" && !Array.isArray(d.headers) ? Object.keys(d.headers).slice(0, 12).join(", ") : "");
const mcpTarget = (d) => {
  const keys = (o) => (o && typeof o === "object" && !Array.isArray(o) ? Object.keys(o).slice(0, 12).join(", ") : "");
  const env = keys(d.env), hdr = keys(d.headers);
  return (String(d.url || [d.command, ...(Array.isArray(d.args) ? d.args : [])].filter((x) => x != null).join(" ")).slice(0, 300)
    + (env ? ` [env: ${env}]` : "") + (hdr ? ` [headers: ${hdr}]` : "")).slice(0, 500);
};
const parseKvList = (items, sep) => {
  const out = {};
  for (const s of [].concat(items || [])) { const str = String(s || ""), i = str.indexOf(sep); if (i > 0) out[str.slice(0, i).trim()] = str.slice(i + 1).trim(); }
  return out;
};
const normSha256 = (s) => (/^[0-9a-f]{64}$/i.test(String(s || "").trim()) ? String(s).trim().toLowerCase() : "");

export function codexCurrentExtRevision() {
  return readCodexExtensionsSnapshot(path.dirname(codexCfgPath())).revision || "";
}

function updateCodexMcpToml(op, spec = {}, opts = {}) {
  const codexHome = path.dirname(codexCfgPath()), name = String(spec.name || "").trim();
  if (!codexHome || !name) return { ok: false, message: tz("名字格式不对") };
  const expectedRevision = opts.expectedRevision !== undefined ? opts.expectedRevision : spec.expectedRevision;
  const res = mutateCodexMcpToml(codexHome, op, spec, {
    rejectDuplicate: op === "add",
    ...(expectedRevision !== undefined ? { expectedRevision } : {}),
    requireExpectedRevision: Boolean(opts.requireExpectedRevision === true),
  });
  if (res.ok) return res;
  const msgMap = {
    not_found: tz("找不到这条 MCP 配置"), duplicate: tz("已经有叫这个名字的 MCP 服务器了"),
    missing_target: tz("缺少命令或地址"), invalid_name: tz("名字格式不对"),
    revision_conflict: tz("配置已被其他地方修改，请刷新后重试"), revision_required: tz("配置已被其他地方修改，请刷新后重试"),
  };
  const isConflict = res.reason === "revision_conflict" || res.reason === "revision_required" || res.code === "REVISION_CONFLICT";
  return {
    ok: false,
    ...(isConflict ? { status: 409, code: "REVISION_CONFLICT" } : {}),
    ...(res.currentRevision ? { currentRevision: res.currentRevision } : {}),
    ...(res.reason ? { reason: res.reason } : {}),
    ...(res.code ? { code: res.code } : {}),
    message: msgMap[res.reason] || tz("保存失败"),
  };
}

function readCodexMcpDef(name) {
  const hit = parseCodexMcpFromToml(readSmallFile(codexCfgPath(), 1 << 20) || "").find((m) => m.name === name);
  return hit ? { ...hit, type: hit.url ? "http" : "stdio" } : null;
}

async function reloadMcpSafe() {
  try {
    const reloadFn = isEnginePortsBound() && typeof poolPort().reloadMcpServers === "function" ? poolPort().reloadMcpServers : reloadCodexMcpServers;
    await reloadFn();
  } catch (e) { log(`[ext] Codex MCP 热重载失败: ${e?.message || e}`); }
}

export async function codexListPlugins() {
  return { installed: [] };
}

export async function codexPluginOp() {
  return { ok: false, message: tz("当前引擎 (Codex) 不使用 Antigravity 插件系统，请改用 .agents/skills 或 MCP") };
}

export async function codexListMcp() {
  const raw = readSmallFile(codexCfgPath(), 1 << 20) || "";
  const mgr = (isEnginePortsBound() ? poolPort().mcpManager?.() : null) || getSharedMcpManager();
  const live = new Map(((mgr?.getCachedStatus?.()?.servers) || []).filter((s) => s?.name).map((s) => [s.name, s]));
  const out = parseCodexMcpFromToml(raw).filter((m) => m.url || m.command).map((m) => {
    const st = live.get(m.name);
    const rawStatus = st ? String(st.status || "unknown").trim().toLowerCase() : "";
    const normLive = rawStatus === "connected" || rawStatus === "running" || rawStatus === "ready" ? "ready"
      : (rawStatus === "starting" || rawStatus === "connecting" ? "starting"
        : (rawStatus === "failed" || rawStatus === "error" || rawStatus === "disconnected" || st?.error ? "failed"
          : (rawStatus === "disabled" ? "disabled" : (st ? (rawStatus || "unknown") : ""))));
    const effectiveDisabled = m.enabled === false || m.hasUnsupportedToolsSubtable === true;
    const status = effectiveDisabled ? "disabled" : (normLive || "configured");
    const ok = !effectiveDisabled && status === "ready" && !st?.error;
    return {
      name: m.name, target: mcpTarget(m) || "~/.codex/config.toml", ok, status,
      liveVerified: !effectiveDisabled && Boolean(st && (status === "ready" || status === "failed")),
      ...(st?.updatedAt ? { verifiedAt: st.updatedAt } : {}),
      disabled: effectiveDisabled, cloud: false, user: true, hdr: headerNames(m),
      ...(st && Array.isArray(st.tools) ? { toolsCount: st.tools.length } : {}),
      ...(st?.authStatus != null ? { authStatus: st.authStatus } : {}),
      ...(st?.error ? { error: st.error } : {}),
    };
  });
  for (const [name, d] of Object.entries(extOff().mcp)) {
    if (!out.some((x) => x.name === name)) out.push({ name, target: mcpTarget(d), ok: false, status: "disabled", disabled: true, cloud: false, user: true, hdr: headerNames(d) });
  }
  return out;
}

export async function codexGetMcp(b) {
  const name = String(b.name || "").trim(), off = extOff();
  const def = readCodexMcpDef(name) || (extIdOk(name) ? off.mcp[name] : null);
  if (!def) return { ok: false, message: tz("找不到这条 MCP 配置（账户连接器不能编辑）") };
  const stdio = def.type !== "http" && def.type !== "sse" && !def.url;
  return {
    ok: true, name, transport: stdio ? "stdio" : (def.type || "http"),
    target: stdio ? [def.command, ...(Array.isArray(def.args) ? def.args : [])].filter((x) => x != null && x !== "").map(quoteStdioArg).join(" ") : String(def.url || ""),
    envNames: Object.keys(def.env || {}), headerNames: Object.keys(def.headers || {}), revision: codexCurrentExtRevision(),
  };
}

export async function codexAddMcp(b, opts = {}) {
  const name = String(b.name || "").trim();
  if (!/^[A-Za-z0-9._-]{1,64}$/.test(name) || badArg(name)) return { ok: false, message: tz("名字只能用字母、数字、点、下划线、横线") };
  const transport = ["stdio", "http", "sse"].includes(b.transport) ? b.transport : "stdio";
  const target = String(b.target || "").trim();
  if (!target) return { ok: false, message: tz("缺少命令或地址") };
  if (transport !== "stdio" && (badArg(target) || !/^https?:\/\/[^\s]+$/i.test(target))) return { ok: false, message: tz("地址要以 http:// 或 https:// 开头") };
  const envs = [].concat(b.env || []);
  if (transport !== "stdio" && envs.length) return { ok: false, message: tz("远程 MCP 不支持环境变量：请求头要写成 Header: 值，例如 Authorization: Bearer 你的令牌") };
  const env = transport === "stdio" ? parseKvList(envs.filter((kv) => /^[A-Za-z_][A-Za-z0-9_]*=/.test(kv)), "=") : {};
  const headers = transport !== "stdio" ? parseKvList([].concat(b.headers || []).filter((h) => String(h).includes(":")), ":") : {};
  const expectedRevision = typeof b.expectedRevision === "string" ? b.expectedRevision : undefined;
  const r = await withExtLock(() => updateCodexMcpToml("add", {
    name, transport, target, parts: transport === "stdio" ? parseStdioTarget(target) : [], env, headers,
  }, { expectedRevision, requireExpectedRevision: Boolean(opts?.requireExpectedRevision) }));
  if (r.ok) await reloadMcpSafe();
  return r;
}

export function codexEditMcp(b, opts = {}) {
  return withExtLock(async () => {
    const name = String(b.name || "").trim(), off = extOff();
    const codexDef = readCodexMcpDef(name);
    const disabled = !codexDef && !!(extIdOk(name) && off.mcp[name]);
    const def = codexDef || (disabled ? off.mcp[name] : null);
    if (!def) return { ok: false, message: tz("找不到这条 MCP 配置（账户连接器不能编辑）") };
    const newName = String(b.newName || name).trim();
    if (!/^[A-Za-z0-9._-]{1,64}$/.test(newName) || badArg(newName)) return { ok: false, message: tz("名字只能用字母、数字、点、下划线、横线") };
    if (newName !== name && (!!readCodexMcpDef(newName) || !!off.mcp[newName])) return { ok: false, message: tz("已经有叫这个名字的 MCP 服务器了") };
    const transport = ["stdio", "http", "sse"].includes(b.transport) ? b.transport : (def.type === "http" || def.type === "sse" ? def.type : "stdio");
    const target = String(b.target || "").trim();
    if (!target) return { ok: false, message: tz("缺少命令或地址") };
    if (transport !== "stdio" && (badArg(target) || !/^https?:\/\/[^\s]+$/i.test(target))) return { ok: false, message: tz("地址要以 http:// 或 https:// 开头") };
    const envs = [].concat(b.env || []).filter((kv) => /^[A-Za-z_][A-Za-z0-9_]*=/.test(kv));
    if (transport !== "stdio" && envs.length) return { ok: false, message: tz("远程 MCP 不支持环境变量：请求头要写成 Header: 值，例如 Authorization: Bearer 你的令牌") };
    const hdrs = [].concat(b.headers || []).filter((h) => String(h).includes(":") && !/^[A-Za-z_][A-Za-z0-9_]*=/.test(h));
    const merged = (oldObj, drops, news, splitAt) => {
      const out = {};
      for (const [k, v] of Object.entries(oldObj || {})) if (!drops.has(k)) out[k] = v;
      for (const s of news) { const i = s.indexOf(splitAt); if (i > 0) out[s.slice(0, i).trim()] = s.slice(i + 1).trim(); }
      return out;
    };
    const dropEnv = new Set([].concat(b.dropEnv || []).map(String).filter((x) => /^[A-Za-z_][A-Za-z0-9_]*$/.test(x)));
    const dropHdr = new Set([].concat(b.dropHeaders || []).map((x) => String(x).trim()).filter(Boolean));
    let nd;
    if (transport !== "stdio") {
      nd = { ...def, type: transport, url: target, headers: merged(def.headers, dropHdr, hdrs, ":") };
      delete nd.serverUrl; delete nd.command; delete nd.args; delete nd.env;
      if (!Object.keys(nd.headers).length) delete nd.headers;
    } else {
      const parts = parseStdioTarget(target);
      if (!parts.length) return { ok: false, message: tz("缺少命令或地址") };
      nd = { ...def, type: "stdio", command: parts[0], args: parts.slice(1), env: merged(def.env, dropEnv, envs, "=") };
      delete nd.url; delete nd.serverUrl; delete nd.headers;
      if (!Object.keys(nd.env).length) delete nd.env;
    }
    if (disabled) {
      if (newName !== name) delete off.mcp[name];
      off.mcp[newName] = nd;
      return saveExtOff(off) ? { ok: true } : { ok: false, message: tz("停用名单写不进去") };
    }
    const expectedRevision = typeof b.expectedRevision === "string" ? b.expectedRevision : undefined;
    const r = updateCodexMcpToml("edit", {
      oldName: name, name: newName, transport, target,
      command: nd.command || "", args: nd.args || [], url: nd.url || "",
      ...(b.cwd !== undefined ? { cwd: String(b.cwd || "").trim() } : {}),
      ...(b.bearerTokenEnvVar !== undefined ? { bearerTokenEnvVar: String(b.bearerTokenEnvVar || "").trim() } : {}),
      env: nd.env || {}, headers: nd.headers || {}, enabled: def.enabled !== false,
    }, { expectedRevision, requireExpectedRevision: Boolean(opts?.requireExpectedRevision) });
    if (r.ok) await reloadMcpSafe();
    return r;
  });
}

export async function codexRemoveMcp(name, opts = {}) {
  const nm = typeof name === "object" && name !== null ? String(name.name ?? "") : String(name ?? "");
  const expectedRevision = typeof opts?.expectedRevision === "string" ? opts.expectedRevision : (typeof name === "object" && typeof name?.expectedRevision === "string" ? name.expectedRevision : undefined);
  if (badArg(nm)) return { ok: false, message: tz("名字格式不对") };
  const r = await withExtLock(() => {
    const res = updateCodexMcpToml("remove", { name: nm }, { expectedRevision, requireExpectedRevision: Boolean(opts?.requireExpectedRevision) });
    if (!res.ok) return res;
    const off = extOff();
    if (extIdOk(nm) && off.mcp[nm]) { delete off.mcp[nm]; saveExtOff(off); }
    return { ok: true, ...(res.revision ? { revision: res.revision } : {}) };
  });
  if (r.ok) await reloadMcpSafe();
  return r;
}

export function codexDisableMcp(name, opts = {}) {
  if (!extIdOk(name) || badArg(name)) return Promise.resolve({ ok: false, message: tz("名字格式不对") });
  const expectedRevision = typeof opts?.expectedRevision === "string" ? opts.expectedRevision : undefined;
  return withExtLock(async () => {
    const r = updateCodexMcpToml("disable", { name }, { expectedRevision, requireExpectedRevision: Boolean(opts?.requireExpectedRevision) });
    if (r.ok) { log(`MCP ${name} 已停用`); await reloadMcpSafe(); }
    return r;
  });
}

export function codexEnableMcp(name, opts = {}) {
  const expectedRevision = typeof opts?.expectedRevision === "string" ? opts.expectedRevision : undefined;
  return withExtLock(async () => {
    if (!extIdOk(name) || badArg(name)) return { ok: false, message: tz("名字格式不对") };
    let r;
    const curDef = readCodexMcpDef(name);
    const revOpts = { expectedRevision, requireExpectedRevision: Boolean(opts?.requireExpectedRevision) };
    if (curDef && (curDef.url || curDef.command)) {
      r = updateCodexMcpToml("enable", { name }, revOpts);
    } else {
      const off = extOff(), def = off.mcp[name];
      if (!def) return { ok: false, message: curDef ? tz("缺少命令或地址") : tz("停用名单里没有它") };
      const isRemote = !!(def.url || def.type === "http" || def.type === "sse");
      const url = isRemote ? String(def.url || "").trim() : "";
      const command = isRemote ? "" : String(def.command || "").trim();
      if (!url && !command) return { ok: false, message: tz("缺少命令或地址") };
      r = updateCodexMcpToml(curDef ? "edit" : "add", {
        oldName: name, name, transport: isRemote ? "http" : "stdio", target: url,
        command, args: isRemote ? [] : (Array.isArray(def.args) ? def.args : []),
        url, cwd: isRemote ? "" : (def.cwd || ""), bearerTokenEnvVar: isRemote ? (def.bearerTokenEnvVar || "") : "",
        env: isRemote ? {} : (def.env || {}), headers: isRemote ? (def.headers || {}) : {}, enabled: true,
      }, revOpts);
      if (r.ok) { const o2 = extOff(); delete o2.mcp[name]; saveExtOff(o2); }
    }
    if (r.ok) { log(`MCP ${name} 已启用`); await reloadMcpSafe(); }
    return r;
  });
}

export function codexForgetMcp(name, opts = {}) {
  const expectedRevision = typeof opts?.expectedRevision === "string" ? opts.expectedRevision : undefined;
  return withExtLock(async () => {
    if (!extIdOk(name) || badArg(name)) return { ok: false, message: tz("名字格式不对") };
    const hadToml = !!readCodexMcpDef(name), off = extOff(), hadOff = !!off.mcp[name];
    if (!hadToml && !hadOff) return { ok: false, message: tz("停用名单里没有它") };
    if (hadToml) { const r = updateCodexMcpToml("remove", { name }, { expectedRevision, requireExpectedRevision: Boolean(opts?.requireExpectedRevision) }); if (!r.ok) return r; }
    if (hadOff) { delete off.mcp[name]; if (!saveExtOff(off)) return { ok: false, message: tz("停用名单写不进去") }; }
    await reloadMcpSafe();
    return { ok: true };
  });
}

export function codexSkillOverrides() {
  const raw = readCodexSkillOverrides(CFG.home);
  const out = {};
  for (const [k, en] of Object.entries(raw)) if (en === false) out[k] = "off";
  return out;
}

export async function codexSetSkillMode(dir, mode, opts = {}) {
  const r = await withExtLock(() => {
    const ucb = ucAppBegin();
    const res = writeCodexSkillOverride(CFG.home, dir, mode !== "off", {
      expectedRevision: opts?.expectedRevision, requireExpectedRevision: Boolean(opts?.requireExpectedRevision),
    });
    if (res.ok) ucAppWrote([".codex/config.toml"], ucb);
    return res;
  });
  if (!r.ok) {
    if (r.reason === "revision_conflict" || r.reason === "revision_required" || r.code === "REVISION_CONFLICT") {
      return { ok: false, status: 409, code: "REVISION_CONFLICT", reason: r.reason || "revision_conflict", currentRevision: r.currentRevision || "", message: r.message || tz("配置文件已被其他操作修改，请刷新后重试") };
    }
    return r;
  }
  log(`Codex 技能 ${dir} → ${mode === "off" ? "off" : "on"}`);
  return { ok: true, ...(r.revision ? { revision: r.revision } : {}) };
}

export function codexToggleComponentSkill(skill, on) {
  const ucb = ucAppBegin();
  const r = writeCodexSkillOverride(CFG.home, skill, on);
  if (!r.ok) throw new Error(r.message || tz("技能开关没写进去"));
  ucAppWrote([".codex/config.toml"], ucb);
  return { ok: true };
}

export function codexListExtraDiscoveredSkills({ userHome = CFG.home, codexHome = "", seen = new Set(), overrides = {}, modes = ["on", "name-only", "user-invocable-only", "off"] } = {}) {
  const items = [];
  const resolvedCodexHome = codexHome || process.env.CODEX_HOME || path.join(userHome, ".codex");
  let discovered = [];
  try {
    const discoverFn = isEnginePortsBound() && typeof poolPort().discoverSkills === "function" ? poolPort().discoverSkills : discoverCodexSkills;
    discovered = discoverFn({ userHome, codexHome: resolvedCodexHome });
  } catch (e) { log(`[ext] discoverSkills 失败: ${e?.message || e}`); return items; }
  for (const s of discovered || []) {
    const dirName = path.basename(String(s?.dir || s?.name || "")).trim();
    if (!dirName || dirName.startsWith(".") || seen.has(dirName)) continue;
    seen.add(dirName);
    const isSystem = s.scope === "system" || String(s.dir || "").includes(`${path.sep}.system${path.sep}`);
    const src = isSystem ? "system" : (s.scope === "user" ? "agents" : (s.scope || "system"));
    const toggleable = !isSystem && src === "agents";
    const mode = toggleable && modes.includes(overrides[dirName]) ? overrides[dirName] : "on";
    items.push({
      dir: dirName, name: String(s.name || dirName), description: String(s.description || ""),
      descEn: "", component: "", official: isSystem, source: src, readonly: true, deletable: false,
      ...(toggleable ? { toggleable: true } : {}), mode,
    });
  }
  return items;
}

export function codexListToggleableSkillDirs() {
  const readNames = (d) => { try { return fs.readdirSync(d, { withFileTypes: true }).filter((e) => !e.name.startsWith(".") && (e.isDirectory() || e.isSymbolicLink())).map((e) => e.name); } catch { /* 技能目录不存在时返回空 */ return []; } };
  return [...new Set([...readNames(activeSkillsDir()), ...readNames(path.join(CFG.home, ".agents", "skills"))])];
}

export function codexGetInstalledCliInfo({ home = CFG.home } = {}) {
  const cm = readCodexLocalMeta(home);
  return { version: cm.version || "", ready: Boolean(cm.ready), binPath: cm.binPath || "" };
}

export function codexIsCliReady({ home = CFG.home } = {}) {
  return Boolean(readCodexLocalMeta(home).ready);
}

export async function codexInstallCliUpdate({ item = "", home = CFG.home } = {}) {
  const target = String(item || "").trim().toLowerCase();
  if (target && target !== "codex") {
    throw Object.assign(new Error(`codex installer rejected mismatched item: ${target}`), { code: "ENGINE_MISMATCH" });
  }
  const script = INSTALL_CODEX_SCRIPT;
  if (!fs.existsSync(script)) throw new Error(`codex install script not found (${script})`);
  const installEnv = { ...process.env, HOME: home, CCAPP_HOME: home, TMPDIR: process.env.TMPDIR || path.join(home, ".cache") };
  delete installEnv.AGY_CLI_DISABLE_AUTO_UPDATE;
  delete installEnv.CCAPP_AGY;
  const out = await new Promise((resolve, reject) => {
    execFile(process.execPath, [script, "--force"], {
      timeout: 10 * 60_000, maxBuffer: 4 << 20,
      env: installEnv,
    }, (e, stdout, stderr) => {
      const tail = String((stdout || "") + "\n" + (stderr || "")).trim().split("\n").slice(-5).join("；");
      if (e) reject(new Error(tail || e.message)); else resolve(String(stdout || ""));
    });
  });
  const vr = verifyCodexGeneration({ home, level: "full", recheck: true });
  if (!vr.ok) throw new Error(tz("Codex CLI 校验未通过（{r}）", { r: vr.reason || "verify_failed" }));
  const gen = resolveCodexGeneration({ home });
  const version = normCodexVer(gen.receipt?.codexVersion || gen.receipt?.version || gen.receipt?.tag || vr.version || "");
  clearVersionCache(false);
  return { ok: true, version, out };
}

export function codexRecheckCliIntegrity({ home = CFG.home, prefix = PREFIX } = {}) {
  const filesDir = prefix ? path.dirname(prefix) : CFG.runtime;
  if (shouldSkipCodexRecheck({ home, filesDir })) return Promise.resolve(null);
  const script = process.env.CCAPP_BIN ? path.join(process.env.CCAPP_BIN, "..", "scripts", "install-codex.mjs") : "";
  return recheckCodexIntegrity({ home, script });
}

export async function codexFetchCliVersions(force, opts = null) {
  const { slot, getOverride, defaultUrl } = codexVersionCacheAccess();
  if (!force && slot.data?.ok && Date.now() - slot.at < 600e3) return slot.data;
  if (slot.inFlight) return slot.inFlight;
  const run = (async () => {
    const checkedAt = Date.now(), eff = opts || getOverride(), urls = eff?.urls || codexManifestUrls(defaultUrl), home = eff?.home || CFG.home;
    let latest = "", remoteDigest = "", remoteTag = "", lastErr = null;
    for (const mUrl of urls) {
      try {
        const m = await fetchCodexManifest({ idleTimeoutMs: 12000, ...(eff?.fetchOpts || {}), manifestUrl: mUrl });
        latest = normCodexVer(m?.codexVersion || m?.version || m?.tag);
        remoteDigest = normSha256(m?.sha256Bin || m?.raw?.sha256_bin || m?.raw?.binSha256 || "");
        remoteTag = String(m?.tag || m?.version || "").trim();
        lastErr = null;
        break;
      } catch (e) { lastErr = e; }
    }
    const gen = resolveCodexGeneration({ home, ...(eff?.binPath ? { binPath: eff.binPath } : {}) });
    const verRes = verifyCodexGeneration({ home, level: "full", recheck: true, require16k: eff?.require16k === true, ...(eff?.binPath ? { binPath: eff.binPath } : {}) });
    const localUsable = isCodexLocalUsable(verRes);
    const fallbackMeta = gen.found ? null : readCodexLocalMeta(home);
    const localVer = normCodexVer(gen.found ? (gen.receipt?.codexVersion || gen.receipt?.version || gen.receipt?.tag) : fallbackMeta?.version);
    const localDigest = normSha256(gen.receipt?.sha256Bin || verRes?.expectedDigest || "");
    const localTag = String(gen.receipt?.tag || gen.receipt?.version || "").trim();
    const localVers = localVer ? [localVer] : [];
    if (latest) {
      const { hasUpdate, sameVersionRebuild } = compareUpdateVersionAndDigest({ installed: localVer, installedDigest: localDigest, installedTag: localTag, remoteLatest: latest, remoteDigest, remoteTag });
      slot.lastVerifiedAt = checkedAt; slot.latestVerified = latest;
      const fresh = buildUpdateFreshness({ installed: localVer, localUsable, installedDigest: localDigest, latestDigest: remoteDigest, installedTag: localTag, latestTag: remoteTag, remoteLatest: latest, hasUpdate, sameVersionRebuild, checkedAt });
      const data = { ok: true, versions: [...new Set([latest, ...localVers])], stable: latest, latest, ...fresh, message: "" };
      slot.at = checkedAt; slot.data = data;
      return data;
    }
    const errorKind = classifyUpdateErrorKind(lastErr);
    const fresh = buildUpdateFreshness({ installed: localVer, localUsable, installedDigest: localDigest, installedTag: localTag, errorKind, prevLastVerifiedAt: slot.lastVerifiedAt, prevLatestVerified: slot.latestVerified, checkedAt, errMsg: lastErr?.message || "" });
    slot.at = 0; slot.data = null;
    return { ok: false, versions: localVers, stable: "", latest: "", ...fresh, message: fresh.statusText || tz("取不到 Codex CLI 版本列表：{err}", { err: lastErr?.message || "" }) };
  })().finally(() => { if (slot.inFlight === run) slot.inFlight = null; });
  slot.inFlight = run;
  return run;
}

export async function codexReconcileCli({ home = CFG.home, prefix = PREFIX } = {}) {
  const exists = (f) => { try { fs.lstatSync(f); return true; } catch { /* 路径不存在返回 false */ return false; } };
  const codexUninstalled = prefix && (exists(path.join(path.dirname(prefix), ".codex-uninstalled")) || exists(path.join(path.dirname(prefix), ".agy-uninstalled")));
  const rec = await reconcileCodexStartup({ home, filesDir: prefix ? path.dirname(prefix) : "" });
  const cm = readCodexLocalMeta(home), out = [];
  if (rec?.legacyUnverifiable) out.push({ key: "codex-legacy", level: "warn", k: tz("发现未分代旧版 Codex CLI，需重装以纳入校验"), v: null, fix: tz("设置 → 更新：重装 Codex CLI"), samples: [rec.legacyBinPath], act: { t: "codex" } });
  if ((!cm.ready && !codexUninstalled) || rec?.repairRequired) {
    out.push({ key: "codex", level: "error", k: tz("找不到 Codex CLI 程序"), v: null, fix: tz("设置 → 更新：重装 Codex CLI"), samples: cm.binPath ? [cm.binPath] : null, act: { t: "codex" } });
  }
  return out;
}

export function codexEngineJunkRoots({ home = CFG.home } = {}) {
  const h = (...r) => path.join(home, ...r);
  return [h(".codex", "log"), h(".codnexture", "shards"), h(".cache", "hachineo-codex-shards")];
}

export async function codexEngineJunkUnits({ home = CFG.home, open, now, junkDays = 30, treeInfo, inUse }) {
  const h = (...r) => path.join(home, ...r), units = [], DAY = 86400e3;
  const old = (st) => now - st.mtimeMs > junkDays * DAY;
  const busy = (p) => (typeof inUse === "function" ? inUse(open, p) : false);
  const fileUnit = (p, kind, st, auto) => units.push({ path: p, kind, bytes: st.size, newest: st.mtimeMs, inUse: busy(p), auto: auto && !busy(p) });
  try {
    for (const n of fs.readdirSync(h(".codex", "log"))) {
      const p = h(".codex", "log", n); let st; try { st = fs.lstatSync(p); } catch { /* 并发消失跳过 */ continue; }
      if (st.isFile()) fileUnit(p, "debug", st, old(st));
    }
  } catch { /* log 目录未创建时跳过 */ }
  for (const dir of [h(".codnexture", "shards"), h(".cache", "hachineo-codex-shards")]) {
    let ns = []; try { ns = fs.readdirSync(dir); } catch { /* 分片目录不存在时跳过 */ }
    for (const n of ns) {
      if (n === "_sqlite") continue;
      const p = path.join(dir, n);
      let st; try { st = fs.lstatSync(p); } catch { /* 条目并发消失跳过 */ continue; }
      if (st.isDirectory()) {
        const t = await treeInfo(p), newest = t.newest || st.mtimeMs, isBusy = busy(p);
        units.push({ path: p, kind: "debug", bytes: t.bytes, newest, inUse: isBusy, auto: t.full && (now - newest > junkDays * DAY) && !isBusy });
      } else if (st.isFile()) fileUnit(p, "debug", st, old(st));
    }
  }
  return units;
}

export async function codexEngineExtraSessionSizes({ home = CFG.home, out, byId, walkMax = 200000, realDir }) {
  const walkRollouts = async (rootDir, seenDirs) => {
    const rr = typeof realDir === "function" ? realDir(rootDir) : rootDir;
    if (!rr || seenDirs.has(rr)) return [];
    seenDirs.add(rr);
    const found = [], stack = [rr];
    let steps = 0;
    while (stack.length && steps < walkMax) {
      const dir = stack.pop();
      let ents = []; try { ents = await fs.promises.readdir(dir, { withFileTypes: true }); } catch { /* 会话子目录不可读跳过 */ continue; }
      for (const ent of ents) {
        if (++steps > walkMax) break;
        if (ent.isSymbolicLink()) continue;
        const full = path.join(dir, ent.name);
        if (ent.isDirectory()) stack.push(full);
        else if (ent.isFile() && ent.name.endsWith(".jsonl")) {
          try { const st = await fs.promises.lstat(full); if (!st.isSymbolicLink() && st.isFile()) found.push({ file: full, name: ent.name, size: st.size }); }
          catch { /* rollout 文件瞬时消失跳过 */ }
        }
      }
      if (steps % 400 === 0) await new Promise((r) => setImmediate(r));
    }
    return found;
  };
  const codexHomes = [path.join(home, ".codex")];
  const envCodexHome = String(process.env.CODEX_HOME || "").trim();
  if (envCodexHome) codexHomes.push(envCodexHome);
  const seenDirs = new Set(), uuidRe = /([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/i;
  for (const base of codexHomes) {
    for (const sub of ["sessions", "archived_sessions"]) {
      for (const item of await walkRollouts(path.join(base, sub), seenDirs)) {
        const m = uuidRe.exec(item.name), id = m ? m[1] : item.name.slice(0, -6), key = id.toLowerCase(), prev = byId.get(key);
        if (prev) prev.bytes += item.size;
        else { const entry = { id, bytes: item.size, file: item.file }; out.push(entry); byId.set(key, entry); }
      }
    }
  }
}

export async function codexEngineProgramEntries({ home = CFG.home, du }) {
  const cm = readCodexLocalMeta(home);
  if (!cm.ready) return { agy: [], claude: [] };
  const rows = [{ version: cm.version || "installed", current: true, bytes: await du(path.join(home, ".codnexture")), engine: "codex" }];
  return { agy: rows, claude: rows };
}

export function codexEngineExtraSessionCleanupPaths({ id, home = CFG.home } = {}) {
  const safeId = String(id || "").replace(/[^A-Za-z0-9._-]/g, "_").slice(0, 120);
  return [path.join(process.env.CODEX_HOME || path.join(home, ".codex"), "tasks", id), ...(safeId ? [path.join(home, ".cache", "codex-artifacts", safeId)] : [])];
}

export function codexArchiveBeforePurge({ sessionId, cwd }) {
  return ensureCodexArchivedBeforePurge({ sessionId, cwd });
}

export function formatCodexLoginCommand(_login, hasCli) {
  if (!hasCli) return { cmd: null, hint: tz("Codex CLI 未安装。请先到 设置 → 更新 安装，再回来登录。") };
  return { cmd: "codex login\r", hint: tz("在终端中运行 codex login 完成 ChatGPT / OpenAI 账户授权。") };
}

function readCodexApiProviderKey(providerId) {
  if (!providerId) return "";
  try {
    const fp = path.join(process.env.CODEX_HOME || path.join(CFG.home, ".codex"), "api-providers.json");
    const st = fs.lstatSync(fp);
    if (st.isSymbolicLink() || !st.isFile() || st.size > (1 << 20)) return "";
    const j = JSON.parse(fs.readFileSync(fp, "utf8"));
    const ent = j?.providers?.[providerId] || j?.[providerId];
    const k = typeof ent?.api_key === "string" && ent.api_key.trim() ? ent.api_key : ent?.apiKey;
    return typeof k === "string" ? k.trim() : "";
  } catch { /* api-providers.json 缺失或不可读时返回空 */ return ""; }
}

export function codexTermKeyMaterial(p = PROVIDER) {
  const rawKey = keyOf(p) || (typeof p?.apiKey === "string" ? p.apiKey.trim() : "") || readCodexApiProviderKey(p?.id);
  return isCodexApiKey(p, rawKey) ? rawKey : "";
}

export async function codexOnProviderSwitched({ prevProviderId, nextProvider, providersMap } = {}) {
  await cleanupCodexProviderRuntime({ id: prevProviderId, reason: "provider_switch", providersMap });
  fetchModels(false, nextProvider ?? PROVIDER).catch(() => { /* 切接口后后台预刷新模型失败不阻断 */ });
}

export async function codexPrepareTermSpawnEnv({ env } = {}) {
  try {
    const pp = proxyPort();
    const tunnel = typeof pp.ensureTunnel === "function" ? await pp.ensureTunnel() : null;
    const tEnv = tunnel && typeof pp.tunnelEnv === "function" ? (pp.tunnelEnv(tunnel) || {}) : {};
    for (const [k, v] of Object.entries(tEnv)) if (typeof v === "string" && v) env[k] = v;
    if (env.HTTPS_PROXY && !env.ALL_PROXY) env.ALL_PROXY = env.HTTPS_PROXY;
    if (env.https_proxy && !env.all_proxy) env.all_proxy = env.https_proxy;
  } catch (e) {
    log(`[term] Codex 网络隧道初始化失败（继续打开终端）: ${e?.message || e}`);
  }
  return env;
}

export async function codexHandleSlashCommand(ctx = {}) {
  const cm = String(ctx.message || "").trim().match(CODEX_SLASH_RE);
  if (!cm) return { handled: false };
  log(`⌘ Codex 命令 /${cm[1].toLowerCase()}`);
  if (typeof ctx.dispatch === "function") {
    return ctx.dispatch({ ...ctx, cmd: cm[1].toLowerCase(), arg: (cm[2] || "").trim() });
  }
  return { handled: false };
}
