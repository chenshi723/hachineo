import fs from "node:fs";
import path from "node:path";
import { execFile } from "node:child_process";
import { CFG, PATHS, PREFIX, tz } from "./config.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { API_KEY, PROVIDER, providerBrief } from "./providers.mjs";
import { agyEnv, claudeBlocked, noGuardBypass, safeMode, safeModePerm } from "./claude.mjs";
import { AUTH_CACHE } from "./login.mjs";
import { LAST_SESSION, RUNS } from "./runs.mjs";
import { NEXT, sendJson } from "./http.mjs";
import { cmdDescs } from "./commands.mjs";
import { authPort, getEngineName } from "./engine-port.mjs";
import {
  engineProfile, readCodexAuthBrief, readCodexLocalMeta, scanCodexLocal,
} from "./engine-catalog.mjs";

// ── 队列忙闲只读端口（由组装端 server.mjs 同步注入，切掉 caps -> queue 反向边） ──
// 未装配、抛错或返回非同步/非法结构时一律保守判 busy=true，绝不视作空闲（防止更新器误打断运行中任务）。
let capsQueueStatusPort = null;

/** 同步绑定队列忙闲快照函数 `() => ({ busy, queued, held })`；传 null 解绑（用于隔离测试）。 */
export function bindCapsQueuePort(fn) {
  if (fn !== null && typeof fn !== "function") {
    throw new TypeError("caps queue status port must be a function or null");
  }
  capsQueueStatusPort = fn;
}

export function isCapsQueuePortBound() {
  return typeof capsQueueStatusPort === "function";
}

function readQueueStatus() {
  if (typeof capsQueueStatusPort !== "function") {
    return { busy: true, queued: 0, held: 0 };
  }
  try {
    const st = capsQueueStatusPort();
    if (!st || typeof st !== "object" || typeof st.then === "function") {
      return { busy: true, queued: 0, held: 0 };
    }
    const queued = Number.isFinite(st.queued) && st.queued >= 0 ? Math.floor(st.queued) : -1;
    const held = Number.isFinite(st.held) && st.held >= 0 ? Math.floor(st.held) : -1;
    if (typeof st.busy !== "boolean" || queued < 0 || held < 0) {
      return { busy: true, queued: 0, held: 0 };
    }
    return { busy: RUNS.size > 0 || st.busy, queued, held };
  } catch {
    // 端口查询异常时保守判忙，防止外壳/更新器误判空闲
    return { busy: true, queued: 0, held: 0 };
  }
}

// ── 能力清单 ──────────────────────────────────────────────────────────
let LAST_INIT = null;          // 最近一次 init / ACP available_commands_update
export const setLastInit = (v) => {
  if (!v || typeof v !== "object") { LAST_INIT = null; return; }
  LAST_INIT = { ...(LAST_INIT || {}), ...v };
};

const LOCAL_UI_COMMANDS = ["clear", "new", "rename", "model", "effort", "autocompact", "login"];

/** 自带命令的名字（常用指令不许和它们重名） */
export const builtinCommands = () => [...engineProfile(getEngineName()).builtinCommands];

/** 扫描 ~/.gemini/antigravity-cli 的本地技能、插件与 MCP 配置（冷启动即可见，无需等首轮对话） */
function scanAgyLocal() {
  const home = CFG.home || process.env.HOME;
  const base = path.join(home, ".gemini", "antigravity-cli");
  const skills = new Set(), plugins = new Set(), mcp = [];
  const readDirs = (d, dst) => {
    try {
      for (const ent of fs.readdirSync(d, { withFileTypes: true })) {
        if (ent.name.startsWith(".")) continue;
        if (ent.isDirectory()) {
          dst.add(ent.name);
        } else if (ent.isSymbolicLink()) {
          try {
            if (fs.statSync(path.join(d, ent.name)).isDirectory()) dst.add(ent.name);
          } catch { /* 忽略失效符号链接 */ }
        }
      }
    } catch { /* 技能或插件目录不存在或不可读时跳过 */ }
  };
  readDirs(path.join(base, "builtin", "skills"), skills);
  readDirs(path.join(base, "skills"), skills);
  readDirs(path.join(home, ".agents", "skills"), skills);
  readDirs(path.join(base, "builtin", "plugins"), plugins);
  readDirs(path.join(base, "plugins"), plugins);
  const mcpSeen = new Set();
  for (const fp of [
    path.join(home, ".gemini", "config", "mcp_config.json"),
    path.join(base, "settings.json"),
  ]) {
    try {
      const j = JSON.parse(fs.readFileSync(fp, "utf8"));
      if (j && j.mcpServers && typeof j.mcpServers === "object") {
        for (const name of Object.keys(j.mcpServers)) {
          if (mcpSeen.has(name)) continue;
          mcpSeen.add(name);
          mcp.push({ name, status: "configured" });
        }
      }
    } catch {}
  }
  return { skills: [...skills].sort(), plugins: [...plugins].sort(), mcp };
}

function stripAgyGlog(s) {
  return String(s || "")
    .split("\n")
    .filter((l) => !/logging before google\.Init:.*Initialized Android local timezone/i.test(l))
    .join("\n")
    .trim();
}

async function runAgySub(args, timeoutMs = 20000) {
  const bin = PATHS.agy;
  if (!bin || !fs.existsSync(bin)) return { out: "", err: tz("Antigravity CLI (agy) 未安装。到 设置 → 更新 里点「安装」即可。"), code: 127, signal: null, timeout: false };
  const blocked = await claudeBlocked();
  if (blocked) return { out: "", err: blocked, code: -1, signal: null, timeout: false };
  return new Promise((resolve) => {
    execFile(bin, args, { cwd: CFG.workspace || CFG.home, env: agyEnv({ sync: false }), encoding: "utf8", timeout: timeoutMs, maxBuffer: 2 << 20 }, (err, stdout, stderr) => {
      resolve({
        out: stripAgyGlog(stdout),
        err: stripAgyGlog(stderr || (err && !stdout ? err.message : "")),
        code: err ? (typeof err.code === "number" ? err.code : 1) : 0,
        signal: err?.signal || null,
        timeout: !!err?.killed,
      });
    });
  });
}

function readCodexRuleStats() {
  const codexHome = process.env.CODEX_HOME || path.join(CFG.home || process.env.HOME || "", ".codex");
  const rulesDir = path.join(codexHome, "rules");
  const out = { rulesDir, files: 0, allow: [], ask: [], deny: [] };
  let ents = [];
  try { ents = fs.readdirSync(rulesDir).filter((f) => f.endsWith(".rules")).sort(); } catch { /* rules 目录尚未创建 */ return out; }
  for (const f of ents) {
    let raw = "";
    try {
      const fp = path.join(rulesDir, f), st = fs.lstatSync(fp);
      if (st.isSymbolicLink() || !st.isFile() || st.size > 512 * 1024) continue;
      raw = fs.readFileSync(fp, "utf8");
      out.files++;
    } catch { /* 读取单个规则文件失败跳过 */ continue; }
    for (const m of raw.matchAll(/prefix_rule\s*\([\s\S]*?pattern\s*=\s*\[([^\]]+)\][\s\S]*?decision\s*=\s*"([^"]+)"[\s\S]*?\)/g)) {
      const toks = [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1]).join(" ");
      const dec = m[2].trim().toLowerCase();
      if (!toks) continue;
      if (dec === "forbidden" || dec === "deny") out.deny.push(`Bash(${toks})`);
      else if (dec === "prompt" || dec === "ask") out.ask.push(`Bash(${toks})`);
      else if (dec === "allow") out.allow.push(`Bash(${toks})`);
    }
  }
  return out;
}

/** 权限规则（能力页「工具」一节标允许 / 询问 / 拒绝用）：Codex 读 $CODEX_HOME/rules/*.rules，AGY 读用户级 settings.json */
function permRules() {
  const r = { allow: [], ask: [], deny: [] };
  if (engineProfile(getEngineName()).isCodex) {
    const cr = readCodexRuleStats();
    r.allow.push(...cr.allow);
    r.ask.push(...cr.ask);
    r.deny.push(...cr.deny);
  } else {
    const h = CFG.home || process.env.HOME;
    for (const fp of [path.join(h, ".gemini", "antigravity-cli", "settings.json"), path.join(h, ".claude", "settings.json")]) {
      try {
        const j = JSON.parse(fs.readFileSync(fp, "utf8")).permissions || {};
        for (const k of ["allow", "ask", "deny"]) if (Array.isArray(j[k])) r[k].push(...j[k].map(String));
      } catch {}
    }
  }
  if (Array.isArray(SETTINGS.allowedTools)) r.allow.push(...SETTINGS.allowedTools);
  if (Array.isArray(SETTINGS.disallowedTools)) r.deny.push(...SETTINGS.disallowedTools);
  return r;
}

function installedAgyVersion() {
  const bin0 = PATHS.agy;
  if (!bin0) return "";
  try {
    const realBin = fs.realpathSync(bin0);
    const bst = fs.statSync(realBin);
    if (!bst.isFile()) return "";
    const dir = path.dirname(realBin);
    const mf = path.join(dir, "manifest.json");
    if (fs.existsSync(mf) && !fs.existsSync(path.join(dir, ".mismatch"))) {
      const mst = fs.statSync(mf);
      // 若二进制 mtime 明显晚于 manifest.json（例如旧版遗留的原地自更新），不盲信旧清单版本号，交由 ACP init 实测版本兜底
      if (bst.mtimeMs <= mst.mtimeMs + 5000) {
        const j = JSON.parse(fs.readFileSync(mf, "utf8"));
        if (typeof j?.version === "string" && /^\d+\.\d+\.\d+/.test(j.version)) return j.version.trim();
      }
    }
  } catch {}
  return "";
}

export function buildCapabilities(dir = "") {
  const init = LAST_INIT || {};
  const prof = engineProfile(getEngineName());
  const codex = prof.isCodex;
  if (codex) {
    const meta = readCodexLocalMeta(CFG.home);
    const localCodex = scanCodexLocal(CFG.home);
    const dynMeta = init.slash_command_meta && typeof init.slash_command_meta === "object" ? init.slash_command_meta : {};
    const rawCmds = Array.isArray(init.slash_commands) && init.slash_commands.length
      ? [...new Set([...LOCAL_UI_COMMANDS, ...init.slash_commands])]
      : [...prof.builtinCommands];
    const cmds = rawCmds.filter((c) => c && !c.startsWith("__"));
    const mine = cmdDescs(dir);
    for (const n of Object.keys(mine)) if (!cmds.includes(n)) cmds.push(n);
    const tools = Array.isArray(init.tools) && init.tools.length ? init.tools : [...prof.builtinTools];
    const skills = Array.isArray(init.skills) && init.skills.length ? init.skills : localCodex.skills;
    const agents = Array.isArray(init.agents) && init.agents.length ? init.agents : [...prof.builtinAgents];
    const mcpServers = Array.isArray(init.mcp_servers) && init.mcp_servers.length ? init.mcp_servers : localCodex.mcp;
    return {
      ready: !!LAST_INIT || meta.ready,
      engine: prof.capsEngine,
      model: SETTINGS.model,
      permissionMode: SETTINGS.permissionMode,
      tools,
      slashCommands: cmds.map((c) => {
        if (prof.commandMeta[c]) return { name: c, ...prof.commandMeta[c] };
        if (mine[c]) return { name: c, cat: "常用指令", desc: mine[c].desc, hint: mine[c].hint, custom: mine[c].scope, local: false };
        if (dynMeta[c]) return { name: c, cat: skills.includes(c) ? "技能" : "Codex", desc: String(dynMeta[c].description || "").slice(0, 140), local: false };
        return { name: c, cat: "其他", desc: "", local: false };
      }),
      skills,
      agents,
      plugins: [],
      mcpServers,
      version: meta.version || init.version || "",
      tier: init.tier || "",
      rules: permRules(),
      settings: SETTINGS,
    };
  }
  const hasAgy = !!(PATHS.agy && fs.existsSync(PATHS.agy));
  const diskAgyVer = hasAgy ? installedAgyVersion() : "";
  const localAgy = hasAgy ? scanAgyLocal() : { skills: [], plugins: [], mcp: [] };
  const dynMeta = init.slash_command_meta && typeof init.slash_command_meta === "object" ? init.slash_command_meta : {};
  const rawCmds = Array.isArray(init.slash_commands) && init.slash_commands.length
    ? [...new Set([...LOCAL_UI_COMMANDS, ...init.slash_commands])]
    : [...prof.builtinCommands];
  const cmds = rawCmds.filter((c) => c && !c.startsWith("__"));
  // 常用指令（commands/*.md）：说明从文件头读；刚建好还没重新报 init 的也先列上
  const mine = cmdDescs(dir);
  for (const n of Object.keys(mine)) if (!cmds.includes(n)) cmds.push(n);
  const tools = Array.isArray(init.tools) && init.tools.length ? init.tools : (hasAgy ? [...prof.builtinTools] : []);
  const skills = Array.isArray(init.skills) && init.skills.length ? init.skills : localAgy.skills;
  const agents = Array.isArray(init.agents) && init.agents.length ? init.agents : (hasAgy ? [...prof.builtinAgents] : []);
  const plugins = Array.isArray(init.plugins) && init.plugins.length
    ? init.plugins.map((p) => (typeof p === "string" ? p : p.name || String(p)))
    : localAgy.plugins;
  const mcpServers = Array.isArray(init.mcp_servers) && init.mcp_servers.length ? init.mcp_servers : localAgy.mcp;
  return {
    ready: !!LAST_INIT || hasAgy,
    engine: prof.capsEngine,
    model: SETTINGS.model,
    permissionMode: SETTINGS.permissionMode,
    tools,
    slashCommands: cmds.map((c) => {
      if (prof.commandMeta[c]) {
        const dynDesc = dynMeta[c]?.description;
        return { name: c, ...prof.commandMeta[c], ...(dynDesc && !prof.commandMeta[c].desc ? { desc: dynDesc } : {}) };
      }
      if (mine[c]) return { name: c, cat: "常用指令", desc: mine[c].desc, hint: mine[c].hint, custom: mine[c].scope, local: false };
      if (dynMeta[c]) return { name: c, cat: skills.includes(c) ? "技能" : "Antigravity", desc: String(dynMeta[c].description || "").slice(0, 140), local: false };
      return { name: c, cat: "其他", desc: "", local: false };
    }),
    skills,
    agents,
    plugins,
    mcpServers,
    version: diskAgyVer || init.version || init.claude_code_version || "",
    tier: init.tier || AUTH_CACHE?.v?.plan || "",
    rules: permRules(),
    settings: SETTINGS,
  };
}

function capabilities(dir = "") { return buildCapabilities(dir); }

// ── 路由：/api/status /api/capabilities /api/cli ──
export async function routeCaps(req, res, u, p) {
  if (req.method === "GET" && p === "/api/status") {
    const qst = readQueueStatus();
    const prof = engineProfile(getEngineName());
    const codex = prof.isCodex;
    const appLabel = codex ? (process.env.CCAPP_APP_NAME || prof.appName) : prof.appName;
    const codexAuth = codex ? readCodexAuthBrief(CFG.home) : null;
    return sendJson(res, 200, {
      app: appLabel,
      engine: prof.capsEngine,
      product: PREFIX ? appLabel : prof.cliShortLabel,   // 界面标题
      pid: process.pid,
      ready: codex ? readCodexLocalMeta(CFG.home).ready : fs.existsSync(PATHS.agy),
      // 登录态厂商也算"就绪"：它不用密钥，用的是 claude 自己的 OAuth 登录
      hasKey: !!API_KEY || !!PROVIDER.login,
      keyMode: PROVIDER.login ? "login" : (API_KEY ? "key" : "none"),
      // 真实的 OAuth 状态（问过才有；unknown 表示问不出，不等于未登录）。界面别只看 loader 在不在（0.6.9 审计 195-G.3）
      auth: codex
        ? { loggedIn: !!codexAuth?.loggedIn, unknown: false, stale: false, verificationRequired: false, verifyUrl: null, at: Date.now() }
        : (AUTH_CACHE && AUTH_CACHE.v ? {
            loggedIn: !!AUTH_CACHE.v.loggedIn, unknown: !!AUTH_CACHE.v.unknown, stale: !!AUTH_CACHE.v.stale,
            verificationRequired: !!AUTH_CACHE.v.verificationRequired, verifyUrl: AUTH_CACHE.v.verifyUrl || null,
            at: AUTH_CACHE.at,
          } : null),
      // 别家填了 Key 也算接上了：会话可以单独选那家（0.3.16 起），首屏不该再叫人去接模型
      otherKey: providerBrief().some((p) => !p.active && p.keyMode === "key" && !(SETTINGS.hiddenProviders || []).includes(p.id)),
      model: SETTINGS.model || PROVIDER.defaultModel || null,
      provider: PROVIDER.id,
      providerLabel: PROVIDER.label || PROVIDER.id,
      providerLabelEn: PROVIDER.labelEn || "",   // 界面不是中文时用（和设置里选接口那张单子同一规则）
      upstream: CFG.upstream,
      nativeModels: !!PROVIDER.nativeModels,
      workspace: CFG.workspace,
      runtime: CFG.runtime,
      uptimeMs: Math.round(process.uptime() * 1000),
      version: "3.0.0",
      appVersion: process.env.CCAPP_APP_VERSION || "",
      busy: qst.busy,
      running: RUNS.size,
      // 挂起的（点了停止、被系统中断的）不会自己发出去，不算「有活要干」：外壳据 queued 判断能不能换工具包
      queued: qst.queued,
      held: qst.held,
      safeMode: safeMode(),
      noGuard: noGuardBypass(),
      hasLedger: !!process.env.CCAPP_LEDGER,
      lastSessionId: LAST_SESSION ? LAST_SESSION.id : null,
      lastSessionAt: LAST_SESSION ? LAST_SESSION.at : null,
    });
  }
  // ── 能力清单 ──
  if (req.method === "GET" && p === "/api/capabilities") {
    return sendJson(res, 200, capabilities(u.searchParams.get("dir") || ""));
  }
  // ── 运行 CLI 子命令取状态（优先走 agy 原生子命令）──
  if (req.method === "GET" && p === "/api/cli") {
    const sub = (u.searchParams.get("cmd") || "").trim();
    const ALLOW = new Set(["mcp list", "agents", "plugin list", "plugins", "doctor", "auth status", "auto-mode"]);
    if (!ALLOW.has(sub)) return sendJson(res, 400, { error: "command not allowed", cmd: sub });
    let r;
    const cliProf = engineProfile(getEngineName());
    if (cliProf.isCodex) {
      const meta = readCodexLocalMeta(CFG.home);
      const loc = scanCodexLocal(CFG.home);
      if (sub === "doctor") {
        const cr = readCodexRuleStats();
        const ruleTotal = cr.allow.length + cr.ask.length + cr.deny.length;
        const lines = [
          `codex-app-server: ${meta.ready ? `${meta.version || "installed"} (${meta.binPath})` : "(not installed)"}`,
          `安全规则 ($CODEX_HOME/rules): ${cr.files} 个文件 / ${ruleTotal} 条 (禁 ${cr.deny.length} · 问 ${cr.ask.length} · 许 ${cr.allow.length})`,
          `技能 (~/.codex/skills + ~/.agents/skills): ${loc.skills.length} 个`,
          `MCP (~/.codex/config.toml): ${loc.mcp.length ? loc.mcp.map((m) => `${m.name} (${m.status})`).join(", ") : "无"}`,
        ];
        r = { out: lines.join("\n"), err: "", code: meta.ready ? 0 : 127, signal: null, timeout: false };
      } else if (sub === "mcp list") {
        const rows = loc.mcp.map((m) => `${m.name}\t${m.transport || "stdio"}\t${m.status === "disabled" ? "disabled" : "enabled"}\t~/.codex/config.toml`);
        r = { out: rows.join("\n"), err: "", code: 0, signal: null, timeout: false };
      } else if (sub === "plugin list" || sub === "plugins") {
        r = { out: "[]", err: "", code: 0, signal: null, timeout: false };
      } else if (sub === "agents") {
        r = { out: cliProf.builtinAgents.join("\n"), err: "", code: 0, signal: null, timeout: false };
      } else if (sub === "auth status") {
        let acct = null;
        try { acct = await authPort().readAccountStatus?.(); } catch { /* 端口未实现时回落本地摘要 */ }
        const st = acct || readCodexAuthBrief(CFG.home);
        const mode = st.authMode || st.authMethod || (st.loggedIn ? "chatgpt" : "none");
        const apiCfg = st.api ? Boolean(st.api.configured) : Boolean(st.hasApiKey);
        const lines = [
          `authMode: ${mode}`,
          `loggedIn: ${Boolean(st.loggedIn)}`,
          ...(st.email ? [`email: ${st.email}`] : []),
          ...(st.plan ? [`plan: ${st.plan}`] : []),
          `apiConfigured: ${apiCfg}`,
          ...(st.providerId ? [`providerId: ${st.providerId}`] : []),
        ];
        r = { out: lines.join("\n"), err: "", code: 0, signal: null, timeout: false };
      } else if (sub === "auto-mode") {
        const wanted = SETTINGS.permissionMode || "default";
        const effective = safeModePerm(wanted);
        const safe = safeMode();
        // Android 无 OS 沙箱：Codex 所有模式（含 bypassPermissions / dontAsk / auto）均以 RPC untrusted 走网关全量仲裁
        const approvalPolicy = "untrusted";
        const lines = [
          `permissionMode: ${wanted}`,
          `effectiveMode: ${effective}`,
          `safeMode: ${safe}`,
          `approvalPolicy: ${approvalPolicy}`,
        ];
        r = { out: lines.join("\n"), err: "", code: 0, signal: null, timeout: false };
      } else {
        r = { out: meta.version || (meta.ready ? "ready" : ""), err: "", code: meta.ready ? 0 : 127, signal: null, timeout: false };
      }
    } else if (PATHS.agy && fs.existsSync(PATHS.agy)) {
      if (sub === "doctor") {
        const [ver, mcp, plg] = await Promise.all([
          runAgySub(["--version"], 8000),
          runAgySub(["mcp", "list"], 12000),
          runAgySub(["plugins", "list"], 12000),
        ]);
        const loc = scanAgyLocal();
        const st = AUTH_CACHE?.v;
        const lines = [
          `Antigravity CLI (agy): ${ver.out || "(unknown)"}`,
          `登录状态: ${st?.loggedIn ? "已登录" + (st.plan ? ` (${st.plan})` : "") + (st.email ? ` · ${st.email}` : "") : st?.verificationRequired ? "待验证 (Verification Required)" : "未登录 / 未探测"}`,
          `内置技能: ${loc.skills.length} 个`,
          `MCP: ${mcp.out || mcp.err || "无"}`,
          `插件: ${plg.out || plg.err || "无"}`,
        ];
        r = { out: lines.join("\n"), err: "", code: ver.code, signal: null, timeout: false };
      } else {
        const map = {
          "mcp list": ["mcp", "list"],
          agents: ["agent"],
          "plugin list": ["plugins", "list"],
          plugins: ["plugins", "list"],
          "auth status": ["models"],
          "auto-mode": ["--version"],
        };
        r = await runAgySub(map[sub] || sub.split(/\s+/), 25000);
      }
    } else {
      r = { out: "", err: tz("Antigravity CLI (agy) 未安装。到 设置 → 更新 里点「安装」即可。"), code: 127, signal: null, timeout: false };
    }
    return sendJson(res, 200, {
      cmd: sub,
      out: (r.out || "").slice(0, 30000),
      err: (r.err || "").slice(0, 4000),
      code: r.code ?? null,
      signal: r.signal || null,
      timeout: !!r.timeout,
    });
  }
  return NEXT;
}
