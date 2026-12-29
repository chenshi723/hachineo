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
import { matchesComponentMcpDef, syncCompMcpRecordsOnEdit } from "./comp-store.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { mcpAddArgs, parseStdioTarget, quoteStdioArg, withExtLock } from "./extension-store.mjs";
import { skillMeta } from "./skill-meta.mjs";
import { evictAcpPoolForExtChange } from "./acp-pool.mjs";
import { agyCmd, agyEnv, claudeBlocked, killTree, stripAgyGlog } from "./claude.mjs";
import { fetchAgyCliVersions } from "./devside-versions.mjs";
export {
  agyEngineExtraSessionSizes,
  agyEngineJunkRoots,
  agyEngineJunkUnits,
  agyEngineProgramEntries,
  agyRecheckCliIntegrity,
  agyReconcileCli,
  agyTermKeyMaterial,
  formatAgyLoginCommand,
} from "./agy-ext-housekeep.mjs";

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
    if (sub === "uninstall") return { args: ["plugin", sub, ...(rest[0] ? [rest[0]] : [])] };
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
    const MAX_OUT = 8 << 20, MAX_ERR = 1 << 20;
    let out = "", err = "", outBytes = 0, errBytes = 0, overflow = false;
    child.stdout.setEncoding("utf8"); child.stderr.setEncoding("utf8");
    child.stdout.on("data", (d) => {
      if (overflow) return;
      outBytes += Buffer.byteLength(d, "utf8");
      if (outBytes > MAX_OUT) { overflow = true; killTree(child); return; }
      out += d;
    });
    child.stderr.on("data", (d) => {
      if (overflow) return;
      errBytes += Buffer.byteLength(d, "utf8");
      if (errBytes > MAX_ERR) { overflow = true; killTree(child); return; }
      err += d;
    });
    const t = setTimeout(() => killTree(child), timeoutMs);
    t.unref?.();
    child.on("close", (code) => {
      clearTimeout(t);
      appWrote(!overflow && code === 0 ? ucb : null);
      resolve({ code: overflow ? -1 : code, out: stripAgyGlog(out), err: overflow ? "output exceeded limit" : stripAgyGlog(err) });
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

function evictAgyPoolSafe(reason) {
  try { evictAcpPoolForExtChange({ reason }); }
  catch (e) { log(`[ext] 扩展变更回收 AGY 空闲进程失败 (${reason})：${e?.message || e}`); }
}

const isSymlinkNoThrow = (p) => { try { return fs.lstatSync(p).isSymbolicLink(); } catch { return false; } };
const mcpConfigPath = () => path.join(CFG.home, ".gemini", "config", "mcp_config.json");

function readMcpConfigDoc() {
  const file = mcpConfigPath();
  const gDir = path.join(CFG.home, ".gemini"), cfgDir = path.join(gDir, "config");
  if (isSymlinkNoThrow(gDir) || isSymlinkNoThrow(cfgDir) || isSymlinkNoThrow(file)) return { ok: false, symlink: true, readError: true, reason: "symlink" };
  let st;
  try { st = fs.lstatSync(file); }
  catch (err) {
    if (err?.code === "ENOENT") return { ok: false, exists: false, readError: false, reason: "enoent" };
    return { ok: false, exists: true, readError: true, reason: String(err?.code || "stat_failed") };
  }
  if (!st.isFile() || st.size > (32 << 20)) return { ok: false, exists: true, readError: true, reason: st.isFile() ? "oversized" : "not_file" };
  const raw = readSmallFile(file, 32 << 20);
  if (raw == null) return { ok: false, exists: true, readError: true, reason: "read_failed" };
  try {
    const doc = JSON.parse(raw || "{}");
    if (!doc || typeof doc !== "object" || Array.isArray(doc)) return { ok: false, exists: true, readError: true, reason: "invalid_json_shape" };
    const servers = doc.mcpServers && typeof doc.mcpServers === "object" && !Array.isArray(doc.mcpServers) ? doc.mcpServers : {};
    return { ok: true, exists: true, readError: false, file, doc, servers };
  } catch { /* mcp_config.json 损坏时回退或报读取异常 */ return { ok: false, exists: true, readError: true, reason: "invalid_json" }; }
}

function writeMcpConfigDoc(file, doc) {
  const gDir = path.join(CFG.home, ".gemini"), cfgDir = path.join(gDir, "config");
  if (isSymlinkNoThrow(gDir) || isSymlinkNoThrow(cfgDir) || isSymlinkNoThrow(file)) return false;
  const ucb = ucAppBegin();
  fs.mkdirSync(cfgDir, { recursive: true });
  if (!writeAtomic(file, JSON.stringify(doc, null, 2) + "\n", { mode: 0o600 })) return false;
  ucAppWrote([".gemini/config/mcp_config.json"], ucb);
  return true;
}

export function agyPluginOp(op, id) {
  if (badArg(id)) return Promise.resolve({ ok: false, message: tz("名字格式不对") });
  return extRun(op === "uninstall" ? ["plugin", "uninstall", id, "--json"] : ["plugin", op, id], 120000).then((r) => {
    const j = lastJson(r.out) || {};
    if (r.code === 0) { evictAgyPoolSafe(`plugin-${op}`); return { ok: true }; }
    return { ok: false, message: j.error || j.message || cliMsg(r) };
  });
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
  return (String(d.url || d.serverUrl || [d.command, ...(Array.isArray(d.args) ? d.args : [])].filter((x) => x != null).join(" ")).slice(0, 300)
    + (env ? ` [env: ${env}]` : "") + (hdr ? ` [headers: ${hdr}]` : "")).slice(0, 500);
};

export async function agyListMcp() {
  const r = await extRun(["mcp", "list"], 90000);
  if (r.code !== 0) return { ok: false, message: cliMsg(r) || tz("读取 MCP 列表失败（退出码 {n}）", { n: r.code }) };
  const out = [];
  for (const rawLine of r.out.replace(/\x1b\[[0-9;]*m/g, "").split("\n")) {
    const line = rawLine.trim();
    if (!line || /^NAME\s+TYPE\s+STATUS\b/i.test(line) || /^[-─=\s]+$/.test(line)) continue;
    const tbl = line.match(/^(\S+)\s+(stdio|http|sse|streamable-http)\s+(enabled|disabled)(?:\s+(.*))?$/i);
    if (tbl) {
      const name = tbl[1].trim(), st = tbl[3].toLowerCase(), def = userMcpDef(name);
      const target = (tbl[4] || "").trim() || (def ? mcpTarget(def) : "");
      out.push({ name, target, ok: st === "enabled", status: st, disabled: st === "disabled", cloud: false, user: !!def, hdr: headerNames(def) });
      continue;
    }
    const m = line.match(/^(.+?): (.+) - ([✔✓✗⚠!]|[^\s]+)\s*(.*)$/u);
    if (!m) continue;
    const name = m[1].trim(), def = userMcpDef(name);
    out.push({ name, target: m[2].trim(), ok: m[3] === "✔" || m[3] === "✓", status: (m[3] + " " + m[4]).trim().slice(0, 200), cloud: name.startsWith("claude.ai "), user: !!def, hdr: headerNames(def) });
  }
  for (const [name, d] of Object.entries(extOff().mcp)) if (!out.some((x) => x.name === name)) out.push({ name, target: mcpTarget(d), ok: false, status: "disabled", disabled: true });
  return out;
}

export async function agyAddMcp(b) {
  const name = String(b.name || "").trim();
  if (!/^[A-Za-z0-9._-]{1,64}$/.test(name) || badArg(name)) return { ok: false, message: tz("名字只能用字母、数字、点、下划线、横线") };
  const rawTr = String(b.transport || "stdio").trim().toLowerCase();
  if (rawTr === "sse") return { ok: false, message: tz("当前引擎不支持 SSE 传输，请改用 http 或 stdio") };
  const transport = rawTr === "http" ? "http" : "stdio";
  const target = String(b.target || "").trim();
  if (!target) return { ok: false, message: tz("缺少命令或地址") };
  if (transport !== "stdio" && (badArg(target) || !/^https?:\/\/[^\s]+$/i.test(target))) return { ok: false, message: tz("地址要以 http:// 或 https:// 开头") };
  const envs = [].concat(b.env || []);
  if (transport !== "stdio" && envs.length) return { ok: false, message: tz("远程 MCP 不支持环境变量：请求头要写成 Header: 值，例如 Authorization: Bearer 你的令牌") };
  const r = await extRun(mcpAddArgs(transport, name, target, envs, [].concat(b.headers || [])), 60000);
  if (r.code !== 0) return { ok: false, message: cliMsg(r) };
  evictAgyPoolSafe("mcp-add");
  return { ok: true };
}

export async function agyRemoveMcp(name, opts = {}) {
  const nm = typeof name === "object" && name !== null ? String(name.name ?? "") : String(name ?? "");
  if (badArg(nm)) return { ok: false, message: tz("名字格式不对") };
  return withExtLock(async () => {
    if (opts?.verifyComponentOwner) {
      const cfgDoc = readMcpConfigDoc();
      const def = userMcpDef(nm) || (extIdOk(nm) ? extOff().mcp[nm] : null);
      if (!def) {
        if (cfgDoc.readError) {
          return { ok: false, notFound: false, transientError: true, reason: cfgDoc.reason || "read_failed", message: tz("配置文件暂时无法读取或格式异常，请稍后重试") };
        }
        return { ok: false, notFound: true, reason: "not_found", message: tz("找不到这条 MCP 配置") };
      }
      if (!matchesComponentMcpDef(opts.verifyComponentOwner, def, PREFIX)) {
        return { ok: true, skipped: "owner_mismatch", ownerMismatch: true };
      }
    }
    const r = await extExecRaw(["mcp", "remove", nm], 60000);
    if (r.code !== 0) return { ok: false, message: cliMsg(r) };
    evictAgyPoolSafe("mcp-remove");
    return { ok: true };
  });
}

export async function agyGetMcp(b) {
  const name = String(b.name || "").trim(), off = extOff();
  const cfgDoc = readMcpConfigDoc();
  const def = userMcpDef(name) || (extIdOk(name) && off.mcp[name]);
  if (!def) {
    if (cfgDoc.readError) {
      return { ok: false, notFound: false, transientError: true, reason: cfgDoc.reason || "read_failed", message: tz("配置文件暂时无法读取或格式异常，请稍后重试") };
    }
    return { ok: false, notFound: true, message: tz("找不到这条 MCP 配置（账户连接器不能编辑）") };
  }
  const stdio = def.type !== "http" && def.type !== "sse" && !def.url && !def.serverUrl;
  return {
    ok: true, name, transport: stdio ? "stdio" : "http",
    target: stdio ? [def.command, ...(Array.isArray(def.args) ? def.args : [])].filter((x) => x != null).map(quoteStdioArg).join(" ") : String(def.url || def.serverUrl || ""),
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
    const cfgDoc = readMcpConfigDoc();
    if (cfgDoc.readError) {
      return { ok: false, notFound: false, transientError: true, reason: cfgDoc.reason || "read_failed", message: tz("配置文件暂时无法读取或格式异常，请稍后重试") };
    }
    const userDef = userMcpDef(name);
    const disabledLegacy = !userDef && !!(extIdOk(name) && off.mcp[name]);
    const def = userDef || (disabledLegacy ? off.mcp[name] : null);
    if (!def) return { ok: false, notFound: true, message: tz("找不到这条 MCP 配置（账户连接器不能编辑）") };
    const newName = String(b.newName || name).trim();
    if (!/^[A-Za-z0-9._-]{1,64}$/.test(newName) || badArg(newName)) return { ok: false, message: tz("名字只能用字母、数字、点、下划线、横线") };
    if (newName !== name && (!!off.mcp[newName] || !!userMcpDef(newName))) return { ok: false, message: tz("已经有叫这个名字的 MCP 服务器了") };
    const rawTr = b.transport != null ? String(b.transport).trim().toLowerCase() : "";
    if (rawTr === "sse") return { ok: false, message: tz("当前引擎不支持 SSE 传输，请改用 http 或 stdio") };
    const transport = rawTr === "stdio" || rawTr === "http" ? rawTr : ((def.type === "http" || def.type === "sse" || def.url || def.serverUrl) ? "http" : "stdio");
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
      nd = { ...def, type: "http", url: target, headers: merged(def.headers, dropHdr, hdrs, ":") };
      delete nd.serverUrl; delete nd.command; delete nd.args; delete nd.env;
      if (!Object.keys(nd.headers).length) delete nd.headers;
    } else {
      const parts = parseStdioTarget(target);
      if (!parts.length) return { ok: false, message: tz("缺少命令或地址") };
      nd = { ...def, type: "stdio", command: parts[0], args: parts.slice(1), env: merged(def.env, dropEnv, envs, "=") };
      delete nd.url; delete nd.serverUrl; delete nd.headers;
      if (!Object.keys(nd.env).length) delete nd.env;
    }
    if (disabledLegacy) {
      if (newName !== name) delete off.mcp[name];
      off.mcp[newName] = nd;
      if (!saveExtOff(off)) return { ok: false, message: tz("停用名单写不进去") };
      syncCompMcpRecordsOnEdit(name, newName, nd, def, PREFIX);
      return { ok: true };
    }
    if (cfgDoc.ok && Object.prototype.hasOwnProperty.call(cfgDoc.servers, name)) {
      const orig = cfgDoc.servers[name] || {};
      const nextEntry = { ...orig, ...nd };
      if (!Object.prototype.hasOwnProperty.call(orig, "type")) delete nextEntry.type;
      if (transport !== "stdio") {
        delete nextEntry.command; delete nextEntry.args; delete nextEntry.env;
        // M01：原生 AGY 1.6.4 HTTP 使用 serverUrl；仅当原条目已是 url 键的同协议更新时保留 url
        const keepLegacyUrl = Object.prototype.hasOwnProperty.call(orig, "url") && !Object.prototype.hasOwnProperty.call(orig, "serverUrl");
        if (keepLegacyUrl) { nextEntry.url = target; delete nextEntry.serverUrl; }
        else { nextEntry.serverUrl = target; delete nextEntry.url; }
        if (!nextEntry.headers || !Object.keys(nextEntry.headers).length) delete nextEntry.headers;
      } else {
        delete nextEntry.url; delete nextEntry.serverUrl; delete nextEntry.headers;
        if (!nextEntry.env || !Object.keys(nextEntry.env).length) delete nextEntry.env;
      }
      const nextServers = { ...cfgDoc.servers };
      if (newName !== name) delete nextServers[name];
      nextServers[newName] = nextEntry;
      if (!writeMcpConfigDoc(cfgDoc.file, { ...cfgDoc.doc, mcpServers: nextServers })) {
        return { ok: false, message: tz("写入 ~/.gemini/config/mcp_config.json 失败") };
      }
      syncCompMcpRecordsOnEdit(name, newName, nextEntry, orig, PREFIX);
      evictAgyPoolSafe("mcp-edit");
      return { ok: true };
    }
    const res = await execAgyEdit(name, newName, nd, def);
    if (res.ok) {
      syncCompMcpRecordsOnEdit(name, newName, nd, def, PREFIX);
      evictAgyPoolSafe("mcp-edit");
    }
    return res;
  });
}

export function agyDisableMcp(name, opts = {}) {
  if (!extIdOk(name) || badArg(name)) return Promise.resolve({ ok: false, message: tz("名字格式不对") });
  return withExtLock(async () => {
    const cfgDoc = readMcpConfigDoc();
    const def = userMcpDef(name);
    if (!def) {
      if (cfgDoc.readError) {
        return { ok: false, notFound: false, transientError: true, reason: cfgDoc.reason || "read_failed", message: tz("配置文件暂时无法读取或格式异常，请稍后重试") };
      }
      return { ok: false, notFound: true, reason: "not_found", message: tz("只能停用你自己加的（用户级）MCP 服务器") };
    }
    if (opts?.verifyComponentOwner && !matchesComponentMcpDef(opts.verifyComponentOwner, def, PREFIX)) {
      return { ok: true, skipped: "owner_mismatch", ownerMismatch: true };
    }
    if (opts?.precheckOnly) return { ok: true };
    const r = await extExecRaw(["mcp", "disable", name], 60000);
    if (r.code !== 0) return { ok: false, message: cliMsg(r) };
    const off = extOff();
    if (off.mcp[name]) { delete off.mcp[name]; saveExtOff(off); }
    evictAgyPoolSafe("mcp-disable");
    log(`MCP ${name} 已停用`);
    return { ok: true };
  });
}

export function agyEnableMcp(name, opts = {}) {
  if (!extIdOk(name) || badArg(name)) return Promise.resolve({ ok: false, message: tz("名字格式不对") });
  return withExtLock(async () => {
    const cfgDoc = readMcpConfigDoc();
    const off = extOff(), userDef = userMcpDef(name), hasUser = !!userDef;
    const def = userDef || off.mcp[name];
    if (!def) {
      if (cfgDoc.readError) {
        return { ok: false, notFound: false, transientError: true, reason: cfgDoc.reason || "read_failed", message: tz("配置文件暂时无法读取或格式异常，请稍后重试") };
      }
      return { ok: false, notFound: true, reason: "not_found", message: tz("停用名单里没有它") };
    }
    if (opts?.verifyComponentOwner && !matchesComponentMcpDef(opts.verifyComponentOwner, def, PREFIX)) {
      return { ok: true, skipped: "owner_mismatch", ownerMismatch: true };
    }
    if (opts?.precheckOnly) return { ok: true };
    if (hasUser) {
      const r = await extExecRaw(["mcp", "enable", name], 60000);
      if (r.code !== 0) return { ok: false, message: cliMsg(r) };
      if (off.mcp[name]) { delete off.mcp[name]; saveExtOff(off); }
      evictAgyPoolSafe("mcp-enable");
      log(`MCP ${name} 已启用`);
      return { ok: true };
    }
    const r = await extExecRaw(["mcp", "add-json", "-s", "user", name, JSON.stringify(def)], 60000);
    if (r.code !== 0) return { ok: false, message: cliMsg(r) };
    const o2 = extOff(); delete o2.mcp[name]; saveExtOff(o2);
    evictAgyPoolSafe("mcp-enable");
    log(`MCP ${name} 已启用`);
    return { ok: true };
  });
}

export function agyForgetMcp(name) {
  if (!extIdOk(name) || badArg(name)) return Promise.resolve({ ok: false, message: tz("名字格式不对") });
  return withExtLock(async () => {
    const off = extOff(), hasUser = !!userMcpDef(name), hasOff = !!off.mcp[name];
    if (!hasUser && !hasOff) return { ok: false, notFound: true, message: tz("停用名单里没有它") };
    if (hasUser) {
      const r = await extExecRaw(["mcp", "remove", name], 60000);
      if (r.code !== 0) return { ok: false, message: cliMsg(r) };
    }
    if (hasOff) {
      delete off.mcp[name];
      if (!saveExtOff(off)) return { ok: false, message: tz("停用名单写不进去") };
    }
    evictAgyPoolSafe("mcp-forget");
    return { ok: true };
  });
}

export const agySkillOverrides = () => ({});
export const agySetSkillMode = async () => ({ ok: false, message: tz("Antigravity 不支持切换技能模式，请通过导入或删除管理技能") });
export const agyToggleComponentSkill = () => ({ ok: true, skipped: "agy-no-skill-overrides" });
export const agyListToggleableSkillDirs = () => [];

/** 扫描 ~/.gemini/config/plugins/<plugin>/skills/<skill>/SKILL.md 中已启用插件自带的真实技能（只读，拒绝软链） */
export function agyListExtraDiscoveredSkills({ userHome = CFG.home, seen = new Set() } = {}) {
  const items = [], gDir = path.join(userHome, ".gemini"), cfgDir = path.join(gDir, "config"), plugRoot = path.join(cfgDir, "plugins");
  if (isSymlinkNoThrow(gDir) || isSymlinkNoThrow(cfgDir) || isSymlinkNoThrow(plugRoot)) return items;
  let cfgPlugins = {};
  try {
    const parsed = JSON.parse(readSmallFile(path.join(cfgDir, "config.json"), 256 << 10) || "{}");
    if (parsed?.plugins && typeof parsed.plugins === "object" && !Array.isArray(parsed.plugins)) cfgPlugins = parsed.plugins;
  } catch { /* config.json 不存在或损坏时按默认启用处理 */ }
  let plugEnts = [];
  try { plugEnts = fs.readdirSync(plugRoot, { withFileTypes: true }); } catch { return items; }
  for (const pe of plugEnts) {
    if (pe.name.startsWith(".") || pe.isSymbolicLink() || !pe.isDirectory()) continue;
    const pDir = path.join(plugRoot, pe.name);
    let plugName = pe.name, plugDisabled = false;
    try {
      const pj = JSON.parse(readSmallFile(path.join(pDir, "plugin.json"), 64 << 10) || "null");
      if (pj && typeof pj === "object" && !Array.isArray(pj)) {
        if (typeof pj.name === "string" && pj.name.trim()) plugName = pj.name.trim();
        if (pj.disabled === true || pj.enabled === false) plugDisabled = true;
      }
    } catch { /* 无 plugin.json 或损坏时沿用目录名 */ }
    if (plugDisabled || cfgPlugins[pe.name]?.enabled === false || cfgPlugins[plugName]?.enabled === false) continue;
    const skillsDir = path.join(pDir, "skills");
    if (isSymlinkNoThrow(skillsDir)) continue;
    let skillEnts = [];
    try { skillEnts = fs.readdirSync(skillsDir, { withFileTypes: true }); } catch { continue; }
    for (const se of skillEnts) {
      if (se.name.startsWith(".") || se.isSymbolicLink() || !se.isDirectory() || seen.has(se.name)) continue;
      const m = skillMeta(path.join(skillsDir, se.name));
      if (!m) continue;
      seen.add(se.name);
      items.push({ dir: se.name, name: m.name || se.name, description: m.description, descEn: "", component: "", official: false, source: `plugin:${plugName}`, readonly: true, deletable: false, toggleable: false, mode: "on" });
    }
  }
  return items;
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

export const agyGetInstalledCliInfo = async () => ({ version: await agyVersionOf(), ready: agyIsCliReady() });
export const agyIsCliReady = () => Boolean(PATHS.agy && fs.existsSync(PATHS.agy));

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

export { fetchAgyCliVersions };
