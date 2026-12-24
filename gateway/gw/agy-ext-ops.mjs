// ─────────────────────────────────────────────────────────────────────
//  agy-ext-ops.mjs —— Antigravity (agy) 扩展、CLI 更新、存储与终端运行时实现（L2）
//
//  由 engine-agy-adapter.mjs 装配进 AGY_ENGINE_PORTS；严禁被非引擎业务模块直接导入。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { execFile, spawn } from "node:child_process";
import { CFG, HERE, PATHS, PREFIX, log, tz } from "./config.mjs";
import { readSmallFile } from "./saferead.mjs";
import { writeAtomic } from "./statefile.mjs";
import { extIdOk, extOff, saveExtOff } from "./extoff.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { mcpAddArgs, parseStdioTarget, quoteStdioArg, withExtLock } from "./extension-store.mjs";
import { activeSkillsDir } from "./skill-meta.mjs";
import { PROVIDER, keyOf } from "./providers.mjs";
import { agyCmd, agyEnv, claudeBlocked, isGeminiApiKey, killTree, ledger, stripAgyGlog } from "./claude.mjs";
import { fetchAgyCliVersions } from "./devside-versions.mjs";
import { termEnv } from "./terminal.mjs";

const INSTALL_AGY_SCRIPT = path.join(HERE, "..", "android", "assets", "scripts", "install-agy.mjs");
const badArg = (...xs) => xs.some((x) => x != null && (!x || x.length > 1024 || x.startsWith("-") || /[\x00-\x1f\x7f]/.test(x)));
const cliMsg = (r) => (r.err || r.out || "").replace(/\x1b\[[0-9;]*m/g, "").trim().slice(-600);
const lastJson = (s) => {
  const t = String(s).trim();
  if (!t) return null;
  try { return JSON.parse(t); } catch { /* 非完整 JSON 时继续查找首字符或尾行 */ }
  for (const ch of ["{", "["]) { const i = t.indexOf(ch); if (i >= 0) { try { return JSON.parse(t.slice(i)); } catch { /* 尝试下一种起止符 */ } } }
  for (const l of t.split("\n").reverse()) { try { return JSON.parse(l); } catch { /* 逐行逆扫，非 JSON 行跳过 */ } }
  return null;
};

function agyExtCmd(args) {
  const [group, sub, ...rest] = args;
  if (group === "plugin") {
    if (sub === "marketplace") return { error: tz("当前引擎 (Antigravity CLI) 暂不支持插件市场管理") };
    if (sub === "list") return { args: ["plugin", "list", ...rest.filter((a) => a !== "--available")] };
    if (sub === "install" || sub === "uninstall") return { args: ["plugin", sub, ...(rest[0] ? [rest[0]] : [])] };
    return { args };
  }
  if (group !== "mcp") return { args };
  if (sub === "get") return { error: tz("当前引擎 (Antigravity CLI) 暂不支持该 MCP 子命令") };
  if (sub === "remove") {
    const out = ["mcp", "remove"];
    for (let i = 0; i < rest.length; i++) if (rest[i] === "-s" || rest[i] === "--scope") i++; else out.push(rest[i]);
    return { args: out };
  }
  if (sub === "add-json") {
    let i = 0;
    while (i < rest.length && (rest[i] === "-s" || rest[i] === "--scope")) i += 2;
    const name = rest[i], rawJson = rest[i + 1];
    let def;
    try { def = JSON.parse(rawJson || "{}"); }
    catch { /* 仅拒绝非法的 JSON 载荷并返回可展示错误 */ return { error: tz("MCP 配置不是合法的 JSON") }; }
    const flags = [], remoteUrl = def.url || def.serverUrl;
    if (remoteUrl || def.type === "http" || def.type === "sse") {
      flags.push("--type", def.type === "sse" ? "http" : (def.type || "http"));
      for (const [k, v] of Object.entries(def.headers || {})) flags.push("--header", `${k}: ${v}`);
      return { args: ["mcp", "add", ...flags, name, String(remoteUrl || "")] };
    }
    flags.push("--type", "stdio");
    for (const [k, v] of Object.entries(def.env || {})) flags.push("-e", `${k}=${v}`);
    return { args: ["mcp", "add", ...flags, name, "--", ...[def.command, ...(Array.isArray(def.args) ? def.args : [])].filter((x) => x != null).map(String)] };
  }
  if (sub === "add") {
    let transport = "stdio", name = "", target = "", afterDash = false;
    const flags = [], cmdParts = [];
    for (let i = 0; i < rest.length; i++) {
      const a = rest[i];
      if (afterDash) { cmdParts.push(a); continue; }
      if (a === "--") { afterDash = true; continue; }
      if (a === "-s" || a === "--scope") { i++; continue; }
      if (a === "--transport" || a === "-t") { transport = rest[++i] || "stdio"; continue; }
      if (a === "-e" || a === "--env") { flags.push("-e", rest[++i] || ""); continue; }
      if (a === "--header" || a === "-H") { flags.push("--header", rest[++i] || ""); continue; }
      if (!name) name = a; else if (!target) target = a; else cmdParts.push(a);
    }
    const stdioCmd = target ? [target, ...cmdParts] : cmdParts;
    const pos = transport === "stdio" ? [name, ...(stdioCmd.length ? ["--", ...stdioCmd] : [])] : [name, target, ...cmdParts];
    return { args: ["mcp", "add", "--type", transport === "stdio" ? "stdio" : "http", ...flags, ...pos] };
  }
  return { args };
}

function extExecRaw(args, timeoutMs = 180000) {
  const mapped = agyExtCmd(args);
  if (mapped.error) return Promise.resolve({ code: -1, out: "", err: mapped.error });
  const writes = ["plugin", "mcp"].includes(args[0]) && !args.includes("list") && !args.includes("get");
  const appWrote = (ucb) => {
    if (!writes) return;
    ucAppWrote([
      ".gemini/config/mcp_config.json", ".gemini/config/config.json", ".gemini/config/hooks.json",
      ".gemini/config/skills.json", ".gemini/config/plugins.json", ".gemini/config/plugins/", ".gemini/config/skills/",
      ".gemini/antigravity-cli/settings.json", ".gemini/antigravity-cli/plugins/",
      ".claude.json", ".claude/settings.json", ".claude/plugins/",
    ], ucb, { ".claude/settings.json": ["enabledPlugins", "extraKnownMarketplaces"] });
  };
  return Promise.resolve().then(() => claudeBlocked()).then((blocked) => blocked ? { code: -1, out: "", err: blocked } : new Promise((resolve) => {
    const [cmd0, args0] = agyCmd(mapped.args);
    const ucb = writes ? ucAppBegin() : null;
    const child = spawn(cmd0, args0, {
      cwd: fs.existsSync(CFG.workspace) ? CFG.workspace : CFG.home,
      env: agyEnv(), stdio: ["ignore", "pipe", "pipe"], detached: true,
    });
    let out = "", err = "";
    child.stdout.setEncoding("utf8"); child.stderr.setEncoding("utf8");
    child.stdout.on("data", (d) => (out += d)); child.stderr.on("data", (d) => (err += d));
    const t = setTimeout(() => killTree(child), timeoutMs);
    child.on("close", (code) => {
      clearTimeout(t);
      appWrote(code === 0 ? ucb : null);
      resolve({ code, out: stripAgyGlog(out), err: stripAgyGlog(err) });
    });
    child.on("error", (e) => {
      clearTimeout(t);
      resolve({ code: -1, out: stripAgyGlog(out), err: stripAgyGlog(err) + e.message });
    });
  }));
}

const extRun = (args, timeoutMs = 180000) => withExtLock(() => extExecRaw(args, timeoutMs));
let PLUGIN_STATE_FLIGHT = null;
export const resetAgyPluginStateFlight = () => { PLUGIN_STATE_FLIGHT = null; };

async function pluginState() {
  if (PLUGIN_STATE_FLIGHT) return PLUGIN_STATE_FLIGHT;
  const p = withExtLock(async () => {
    const r = await extExecRaw(["plugin", "list", "--json"], 120000);
    const j = lastJson(r.out), jo = j && typeof j === "object" && !Array.isArray(j) ? j : null;
    if (r.code !== 0) {
      throw new Error(String(jo?.error || jo?.message || cliMsg(r) || tz("没有输出（退出码 {n}）", { n: r.code })).slice(-600));
    }
    if (j == null) {
      if (!String(r.out || "").trim()) return [];
      throw new Error(cliMsg(r) || tz("agy plugin list 没有输出"));
    }
    if (typeof j !== "object") throw new Error("agy plugin list --json: unexpected response");
    const list = Array.isArray(j) ? j : Array.isArray(j.installed) ? j.installed : Array.isArray(j.plugins) ? j.plugins : null;
    if (list) return list;
    throw new Error(String(j.error || j.message || "agy plugin list --json: installed must be an array"));
  }).finally(() => { if (PLUGIN_STATE_FLIGHT === p) PLUGIN_STATE_FLIGHT = null; });
  PLUGIN_STATE_FLIGHT = p;
  return p;
}

export async function agyListPlugins() {
  try {
    const installed = await pluginState();
    return {
      installed: installed.map((p) => ({ id: p.id || p.name, version: p.version, scope: p.scope, enabled: p.enabled !== false, installedAt: p.installedAt })),
    };
  } catch (e) {
    return { ok: false, message: tz("读取失败：{msg}", { msg: String(e?.message || e || "agy plugin list").slice(-600) }) };
  }
}

export async function agyPluginOp(op, id) {
  if (badArg(id)) return { ok: false, message: tz("名字格式不对") };
  const r = await extRun(op === "uninstall" ? ["plugin", "uninstall", id, "--json"] : ["plugin", op, id], 120000);
  const j = lastJson(r.out) || {};
  return r.code === 0 ? { ok: true } : { ok: false, message: j.error || j.message || cliMsg(r) };
}

function userMcpDef(name) {
  for (const fp of [path.join(CFG.home, ".gemini", "config", "mcp_config.json"), path.join(CFG.home, ".gemini", "antigravity-cli", "settings.json"), path.join(CFG.home, ".claude.json")]) {
    try {
      const d = JSON.parse(readSmallFile(fp, 32 << 20) || "{}")?.mcpServers?.[name];
      if (d && typeof d === "object" && !Array.isArray(d)) return d.serverUrl && !d.url ? { ...d, type: d.type || "http", url: d.serverUrl } : d;
    } catch { /* 单个候选配置文件缺失或 JSON 损坏时继续探测后续文件 */ }
  }
  return null;
}

const headerNames = (d) => {
  const h = d && d.headers;
  return h && typeof h === "object" && !Array.isArray(h) ? Object.keys(h).slice(0, 12).join(", ") : "";
};

const mcpTarget = (d) => {
  const keys = (o) => (o && typeof o === "object" && !Array.isArray(o) ? Object.keys(o).slice(0, 12).join(", ") : "");
  const env = keys(d.env), hdr = keys(d.headers);
  return (String(d.url || [d.command, ...(Array.isArray(d.args) ? d.args : [])].filter((x) => x != null).join(" ")).slice(0, 300)
    + (env ? ` [env: ${env}]` : "") + (hdr ? ` [headers: ${hdr}]` : "")).slice(0, 500);
};

export async function agyListMcp() {
  const r = await extRun(["mcp", "list"], 90000);
  const out = [];
  for (const rawLine of r.out.replace(/\x1b\[[0-9;]*m/g, "").split("\n")) {
    const line = rawLine.trim();
    if (!line || /^NAME\s+TYPE\s+STATUS\b/i.test(line) || /^[-─=\s]+$/.test(line)) continue;
    const tbl = line.match(/^(\S+)\s+(stdio|http|sse)\s+(enabled|disabled)\s+(.+)$/i);
    if (tbl) {
      const name = tbl[1].trim(), st = tbl[3].toLowerCase(), target = tbl[4].trim();
      const def = userMcpDef(name);
      out.push({ name, target, ok: st === "enabled", status: st, cloud: false, user: !!def, hdr: headerNames(def) });
      continue;
    }
    const m = line.match(/^(.+?): (.+) - ([✔✓✗⚠!]|[^\s]+)\s*(.*)$/u);
    if (!m) continue;
    const name = m[1].trim();
    const def = userMcpDef(name);
    out.push({ name, target: m[2].trim(), ok: m[3] === "✔" || m[3] === "✓", status: (m[3] + " " + m[4]).trim().slice(0, 200), cloud: name.startsWith("claude.ai "), user: !!def, hdr: headerNames(def) });
  }
  for (const [name, d] of Object.entries(extOff().mcp)) if (!out.some((x) => x.name === name)) out.push({ name, target: mcpTarget(d), ok: false, status: "", disabled: true });
  return out;
}

export async function agyAddMcp(b) {
  const name = String(b.name || "").trim();
  if (!/^[A-Za-z0-9._-]{1,64}$/.test(name) || badArg(name)) return { ok: false, message: tz("名字只能用字母、数字、点、下划线、横线") };
  const transport = ["stdio", "http", "sse"].includes(b.transport) ? b.transport : "stdio";
  const target = String(b.target || "").trim();
  if (!target) return { ok: false, message: tz("缺少命令或地址") };
  if (transport !== "stdio" && (badArg(target) || !/^https?:\/\/[^\s]+$/i.test(target))) return { ok: false, message: tz("地址要以 http:// 或 https:// 开头") };
  const envs = [].concat(b.env || []);
  if (transport !== "stdio" && envs.length) return { ok: false, message: tz("远程 MCP 不支持环境变量：请求头要写成 Header: 值，例如 Authorization: Bearer 你的令牌") };
  const r = await extRun(mcpAddArgs(transport, name, target, envs, [].concat(b.headers || [])), 60000);
  return r.code === 0 ? { ok: true } : { ok: false, message: cliMsg(r) };
}

export async function agyRemoveMcp(name) {
  const nm = typeof name === "object" && name !== null ? String(name.name ?? "") : String(name ?? "");
  if (badArg(nm)) return { ok: false, message: tz("名字格式不对") };
  const r = await extRun(["mcp", "remove", nm], 60000);
  return r.code === 0 ? { ok: true } : { ok: false, message: cliMsg(r) };
}

export async function agyGetMcp(b) {
  const name = String(b.name || "").trim(), off = extOff();
  const def = (extIdOk(name) && off.mcp[name]) || userMcpDef(name);
  if (!def) return { ok: false, message: tz("找不到这条 MCP 配置（账户连接器不能编辑）") };
  const stdio = def.type !== "http" && def.type !== "sse";
  return {
    ok: true, name, transport: stdio ? "stdio" : (def.type || "http"),
    target: stdio ? [def.command, ...(Array.isArray(def.args) ? def.args : [])].filter((x) => x != null).map(quoteStdioArg).join(" ") : String(def.url || ""),
    envNames: Object.keys(def.env || {}), headerNames: Object.keys(def.headers || {}),
  };
}

async function execAgyEdit(name, newName, nd, oldDef) {
  const rm = await extExecRaw(["mcp", "remove", name], 60000);
  if (rm.code !== 0) return { ok: false, message: cliMsg(rm) };
  const r = await extExecRaw(["mcp", "add-json", "-s", "user", newName, JSON.stringify(nd)], 60000);
  if (r.code === 0) return { ok: true };
  const back = await extExecRaw(["mcp", "add-json", "-s", "user", name, JSON.stringify(oldDef)], 60000);
  return {
    ok: false,
    message: back.code === 0
      ? tz("保存失败：{msg}，旧配置已原样恢复", { msg: cliMsg(r) })
      : tz("保存失败：{msg}，而且旧配置没能恢复，请手动检查", { msg: cliMsg(r) }),
  };
}

export function agyEditMcp(b) {
  return withExtLock(async () => {
    const name = String(b.name || "").trim(), off = extOff();
    const disabled = !!(extIdOk(name) && off.mcp[name]);
    const def = disabled ? off.mcp[name] : userMcpDef(name);
    if (!def) return { ok: false, message: tz("找不到这条 MCP 配置（账户连接器不能编辑）") };
    const newName = String(b.newName || name).trim();
    if (!/^[A-Za-z0-9._-]{1,64}$/.test(newName) || badArg(newName)) return { ok: false, message: tz("名字只能用字母、数字、点、下划线、横线") };
    if (newName !== name && (!!off.mcp[newName] || !!userMcpDef(newName))) return { ok: false, message: tz("已经有叫这个名字的 MCP 服务器了") };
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
    return execAgyEdit(name, newName, nd, def);
  });
}

export function agyDisableMcp(name) {
  if (!extIdOk(name) || badArg(name)) return Promise.resolve({ ok: false, message: tz("名字格式不对") });
  return withExtLock(async () => {
    const def = userMcpDef(name);
    if (!def) return { ok: false, message: tz("只能停用你自己加的（用户级）MCP 服务器") };
    const off = extOff();
    off.mcp[name] = def;
    if (!saveExtOff(off)) return { ok: false, message: tz("停用名单写不进去") };
    const r = await extExecRaw(["mcp", "remove", "-s", "user", name], 60000);
    if (r.code !== 0) { const o2 = extOff(); delete o2.mcp[name]; saveExtOff(o2); return { ok: false, message: cliMsg(r) }; }
    log(`MCP ${name} 已停用`);
    return { ok: true };
  });
}

export function agyEnableMcp(name) {
  return withExtLock(async () => {
    const off = extOff(), def = extIdOk(name) ? off.mcp[name] : null;
    if (!def) return { ok: false, message: tz("停用名单里没有它") };
    const r = await extExecRaw(["mcp", "add-json", "-s", "user", name, JSON.stringify(def)], 60000);
    if (r.code !== 0) return { ok: false, message: cliMsg(r) };
    const o2 = extOff(); delete o2.mcp[name]; saveExtOff(o2);
    log(`MCP ${name} 已启用`);
    return { ok: true };
  });
}

export function agyForgetMcp(name) {
  return withExtLock(async () => {
    const off = extOff();
    if (!extIdOk(name) || !off.mcp[name]) return { ok: false, message: tz("停用名单里没有它") };
    delete off.mcp[name];
    return saveExtOff(off) ? { ok: true } : { ok: false, message: tz("停用名单写不进去") };
  });
}

const USER_SETTINGS = () => path.join(CFG.home, ".claude", "settings.json");
function readSettingsFile(file) {
  const txt = readSmallFile(file, 1 << 20);
  if (txt == null) { try { fs.lstatSync(file); return { error: "unreadable or not a regular file", exists: true }; } catch { return { j: {}, exists: false }; } }
  if (!txt.trim()) return { j: {}, exists: true };
  try {
    const j = JSON.parse(txt);
    if (!j || typeof j !== "object" || Array.isArray(j)) throw new Error("not an object");
    return { j, exists: true };
  } catch (e) { return { error: e.message, badJson: true, exists: true }; }
}

export function agySkillOverrides() {
  const r = readSettingsFile(USER_SETTINGS());
  const o = r.j && r.j.skillOverrides;
  return o && typeof o === "object" && !Array.isArray(o) ? o : {};
}

function writeUserSettingRaw(key, edit) {
  const file = USER_SETTINGS(), r = readSettingsFile(file);
  if (r.error) throw new Error(r.badJson ? tz("~/.claude/settings.json 不是合法的 JSON，先修好它") : r.error);
  const j = r.j;
  if (edit(j) === false) return { ok: true, changed: false };
  const ucb = ucAppBegin();
  fs.mkdirSync(path.dirname(file), { recursive: true });
  if (r.exists) { try { writeAtomic(file + ".bak", fs.readFileSync(file)); } catch { /* 备份写失败不阻断主配置落盘 */ } }
  if (!writeAtomic(file, JSON.stringify(j, null, 2) + "\n")) throw new Error(tz("写入 ~/.claude/settings.json 失败"));
  ucAppWrote([".claude/settings.json"], ucb, { ".claude/settings.json": [key] });
  return { ok: true, changed: true };
}

function writeSkillOverridesRaw(edit) {
  return writeUserSettingRaw("skillOverrides", (j) => {
    const cur = j.skillOverrides && typeof j.skillOverrides === "object" && !Array.isArray(j.skillOverrides) ? { ...j.skillOverrides } : {};
    edit(cur);
    if (Object.keys(cur).length) j.skillOverrides = cur; else delete j.skillOverrides;
  });
}

export async function agySetSkillMode(dir, mode) {
  await withExtLock(() => writeSkillOverridesRaw((o) => { if (mode === "on") delete o[dir]; else o[dir] = mode; }));
  log(`技能 ${dir} → ${mode}`);
  return { ok: true };
}

export function agyToggleComponentSkill(skill, on) {
  writeSkillOverridesRaw((o) => { if (on) { if (o[skill] === "off") delete o[skill]; } else o[skill] = "off"; });
  return { ok: true };
}

export function agyListToggleableSkillDirs() {
  try {
    return fs.readdirSync(activeSkillsDir(), { withFileTypes: true })
      .filter((d) => !d.name.startsWith(".") && (d.isDirectory() || d.isSymbolicLink()))
      .map((d) => d.name);
  } catch { /* 技能目录不存在或不可读时返回空列表 */ return []; }
}

function agyVersionOf() {
  return new Promise((ok) => {
    const bin = PATHS.agy;
    if (!bin || !fs.existsSync(bin)) return ok("");
    execFile(bin, ["--version"], {
      timeout: 15000,
      env: { ...process.env, AGY_CLI_DISABLE_AUTO_UPDATE: "true", DBUS_SESSION_BUS_ADDRESS: process.env.DBUS_SESSION_BUS_ADDRESS || "unix:path=/nonexistent" },
    }, (_e, out, err) => {
      const m = String(out || err || "").match(/\b(\d+\.\d+\.\d+(?:-[0-9A-Za-z.+-]+)?)\b/);
      if (m) return ok(m[1]);
      try { ok(path.basename(fs.realpathSync(path.join(path.dirname(bin), "..", "current")))); }
      catch { /* 无法读取 current 软链 */ ok(""); }
    });
  });
}

export async function agyGetInstalledCliInfo() {
  const version = await agyVersionOf();
  return { version, ready: agyIsCliReady() };
}

export function agyIsCliReady() {
  return Boolean(PATHS.agy && fs.existsSync(PATHS.agy));
}

export async function agyInstallCliUpdate({ want, item = "", home = CFG.home } = {}) {
  const target = String(item || "").trim().toLowerCase();
  if (target && target !== "agy" && target !== "claude") {
    throw Object.assign(new Error(`agy installer rejected mismatched item: ${target}`), { code: "ENGINE_MISMATCH" });
  }
  const script = INSTALL_AGY_SCRIPT;
  if (!fs.existsSync(script)) throw new Error(tz("找不到 agy 安装脚本（{p}）", { p: script }));
  const out = await new Promise((resolve, reject) => {
    execFile(process.execPath, [script, want], {
      timeout: 10 * 60_000, maxBuffer: 4 << 20,
      env: { ...process.env, HOME: home, CCAPP_HOME: home, TMPDIR: process.env.TMPDIR || path.join(home, ".cache"), AGY_CLI_DISABLE_AUTO_UPDATE: "true" },
    }, (e, stdout, stderr) => {
      const tail = String((stdout || "") + "\n" + (stderr || "")).trim().split("\n").slice(-5).join("；");
      if (e) reject(new Error(tail || e.message)); else resolve(String(stdout || ""));
    });
  });
  const v = await agyVersionOf();
  if (want !== "stable" && want !== "latest" && v !== want) {
    throw new Error(tz("新版试跑失败（--version 得到「{v}」）", { v: v || "?" }));
  }
  return { ok: true, version: v || want, out };
}

export function agyRecheckCliIntegrity({ home = CFG.home, prefix = PREFIX } = {}) {
  const agyDest = path.join(home, ".local", "share", "hachineo", "agy");
  const agyScript = process.env.CCAPP_BIN ? path.join(process.env.CCAPP_BIN, "..", "scripts", "install-agy.mjs") : "";
  let pending = false;
  try { pending = fs.readdirSync(agyDest).some((d) => /^\d/.test(d) && fs.existsSync(path.join(agyDest, d, "agy")) && (fs.existsSync(path.join(agyDest, d, ".mismatch")) || !fs.existsSync(path.join(agyDest, d, "manifest.json")))); } catch { /* 目录未就绪或不可读时跳过本轮补核 */ }
  if (!pending || !agyScript || !prefix || !fs.existsSync(agyScript)) return Promise.resolve(null);
  return new Promise((resolve) => {
    execFile(path.join(prefix, "bin", "node"), [agyScript, "--recheck"], { env: termEnv(), timeout: 600000 }, (e, out) => {
      const msg = String(out || "").trim();
      if (msg) log("[agy 补核] " + msg.replace(/\n/g, "；"));
      if (e && e.code === 3) ledger("verify", false, "Antigravity CLI 与本地清单 sha256 不符", msg);
      else if (/^✓/m.test(msg)) ledger("verify", true, "Antigravity CLI 已完成 sha256 校验", msg);
      resolve({ ok: !e, msg });
    });
  });
}

export function agyReconcileCli({ prefix = PREFIX } = {}) {
  const exists = (f) => { try { fs.lstatSync(f); return true; } catch { /* 路径不存在时返回 false */ return false; } };
  const agyUninstalled = prefix && (exists(path.join(path.dirname(prefix), ".agy-uninstalled")) || exists(path.join(path.dirname(prefix), ".claude-uninstalled")));
  if (PATHS.agy && !fs.existsSync(PATHS.agy) && !agyUninstalled) {
    return [{ key: "agy", level: "error", k: tz("找不到 Antigravity CLI (agy) 程序"), v: null, fix: tz("设置 → 更新：重装 Antigravity CLI (agy)"), samples: [PATHS.agy], act: { t: "agy" } }];
  }
  return [];
}

export function agyEngineJunkRoots({ home = CFG.home } = {}) {
  const h = (...r) => path.join(home, ...r);
  return [h(".claude", "debug"), h(".claude", "shell-snapshots"), h(".claude", "backups"), h(".cache", "claude-cli-nodejs")];
}

export function agyEngineJunkUnits({ home = CFG.home, open, live, now, junkDays = 30, keepBackups = 5, inUse }) {
  const h = (...r) => path.join(home, ...r), units = [], DAY = 86400e3;
  const old = (st) => now - st.mtimeMs > junkDays * DAY;
  const busy = (p) => (typeof inUse === "function" ? inUse(open, p) : false);
  const fileUnit = (p, kind, st, auto) => units.push({ path: p, kind, bytes: st.size, newest: st.mtimeMs, inUse: busy(p), auto: auto && !busy(p) });
  const each = (dir, fn) => { let ns = []; try { ns = fs.readdirSync(dir); } catch { /* 目录不可读时跳过 */ } for (const n of ns) { const p = path.join(dir, n); let st; try { st = fs.lstatSync(p); } catch { /* 条目并发消失跳过 */ continue; } fn(p, n, st); } };
  each(h(".claude", "debug"), (p, n, st) => { if (!st.isFile()) return; fileUnit(p, "debug", st, old(st) && !live.has(n.replace(/\.txt$/, ""))); });
  each(h(".claude", "shell-snapshots"), (p, _n, st) => { if (st.isFile()) fileUnit(p, "snapshot", st, old(st)); });
  const backs = [];
  each(h(".claude", "backups"), (p, n, st) => { if (st.isFile() && n.startsWith(".claude.json.backup")) backs.push({ p, st }); });
  backs.sort((a, b) => b.st.mtimeMs - a.st.mtimeMs).forEach((b, i) => fileUnit(b.p, "backup", b.st, i >= keepBackups));
  each(h(".cache", "claude-cli-nodejs"), (pp, _n, st) => {
    if (!st.isDirectory()) return;
    each(pp, (lp, ln, lst) => { if (lst.isDirectory() && ln.startsWith("mcp-logs-")) each(lp, (f, _fn2, fst) => { if (fst.isFile()) fileUnit(f, "mcp-log", fst, old(fst)); }); });
  });
  return units;
}

export async function agyEngineExtraSessionSizes({ home = CFG.home, out, treeInfo }) {
  for (const entry of out) {
    entry.bytes += (await treeInfo(path.join(home, ".claude", "file-history", entry.id))).bytes;
  }
}

export async function agyEngineProgramEntries({ home = CFG.home, agyPath = PATHS.agy, du }) {
  const h = (...r) => path.join(home, ...r);
  const agyDir = agyPath && path.basename(path.dirname(agyPath)) === "current" ? path.dirname(path.dirname(agyPath)) : h(".local", "share", "hachineo", "agy");
  const claudeDir = h(".local", "share", "cccodroid", "claude");
  const scanCliDir = async (dir, engine) => {
    const list = [];
    let cur = ""; try { cur = path.basename(fs.realpathSync(path.join(dir, "current"))); } catch { /* 无 current 软链 */ }
    try {
      for (const v of fs.readdirSync(dir)) if (v !== "current" && fs.lstatSync(path.join(dir, v)).isDirectory()) list.push({ version: v, current: v === cur, bytes: await du(path.join(dir, v)), engine });
    } catch { /* CLI 目录尚未初始化 */ }
    return list;
  };
  const agy = await scanCliDir(agyDir, "agy");
  const claude = path.resolve(claudeDir) === path.resolve(agyDir) ? [] : await scanCliDir(claudeDir, "claude");
  return { agy, claude: [...agy, ...claude] };
}

export function formatAgyLoginCommand(login, hasAgy) {
  const enterprise = login === "enterprise" || login === "console" || login === "business";
  if (!hasAgy) return { cmd: null, hint: tz("Antigravity CLI (agy) 未安装。请先到 设置 → 更新 安装，再回来登录。") };
  return {
    cmd: "SSH_CONNECTION=1 agy\r",
    hint: enterprise
      ? tz("企业账号登录：在 agy 登录界面选择「Use a Google Cloud project」→「Continue with Google Cloud」，用企业账号完成授权。")
      : tz("个人账号登录：在 agy 登录界面选择「Google OAuth」，用个人 Google 账号完成授权。"),
  };
}

export function agyTermKeyMaterial(p = PROVIDER) {
  const rawKey = keyOf(p) || (typeof p?.apiKey === "string" ? p.apiKey.trim() : "");
  return isGeminiApiKey(p, rawKey) ? rawKey : "";
}

export { fetchAgyCliVersions };
