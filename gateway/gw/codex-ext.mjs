// ─────────────────────────────────────────────────────────────────────
//  codex-ext.mjs —— Codex 扩展生态管理（MCP / Skills / Subagents /
//                    backgroundTerminals 四步联清 / Plan Mode）（L1）
//
//  硬约束：
//    · MCP 严禁任何定时轮询 mcpServerStatus/list（#38171），仅按需或事件驱动刷新
//    · Skills 按 Repo (.agents/skills) > User ($HOME/.agents/skills) > System ($CODEX_HOME/skills) 发现并去重，跳过软链 SKILL.md
//    · Subagents 追踪父子 threadId 与 canAcceptDirectInput，停止时先停叶子再停父线程
//    · backgroundTerminals 四步联清：stop RPC → SIGTERM → SIGKILL(by CCAPP_RUN_ID) → state purge
//    · Plan Mode 透传 collaborationMode 对象并维护计划状态标记
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, sleep } from "./config.mjs";
import { redactSecrets } from "./codex-guard.mjs";
import { isPidAlive } from "./codex-client.mjs";
import { DEFAULT_CODEX_POOL, killRunChildren } from "./codex-pool.mjs";

// ── 1. MCP 按需与事件驱动管理（严禁定时轮询） ────────────────────────

function normalizeMcpToolsList(rawTools) {
  if (Array.isArray(rawTools)) return rawTools;
  if (rawTools && typeof rawTools === "object") return Object.keys(rawTools);
  return [];
}

function normalizeMcpRuntimeStatus(rawStatus, errText = "") {
  const s = String(rawStatus || "").trim().toLowerCase();
  if (s === "ready" || s === "connected" || s === "running") return "ready";
  if (s === "starting" || s === "connecting" || s === "initializing") return "starting";
  if (s === "failed" || s === "error" || s === "disconnected") return "failed";
  if (s === "disabled") return "disabled";
  if (s === "configured") return "configured";
  if (errText) return "failed";
  return s || "unknown";
}

export function createMcpManager() {
  const servers = new Map(); // serverName -> { name, status, tools, authStatus, error, threadId, environmentId, updatedAt }
  let lastRefreshAt = 0;

  const listOnDemand = async (client, { serverName = null, threadId = null, environmentId = null, detail = "toolsAndAuthOnly", maxPages = 20 } = {}) => {
    if (!client || typeof client.request !== "function") throw new TypeError("MCP listOnDemand requires codex client");
    const baseParams = { detail };
    if (serverName) baseParams.serverName = String(serverName);
    if (threadId) baseParams.threadId = String(threadId);
    const seenCursors = new Set();
    const collected = [];
    let cursor = null;
    for (let page = 0; page < Math.max(1, Number(maxPages) || 20); page++) {
      const params = cursor ? { ...baseParams, cursor } : baseParams;
      const res = await client.request("mcpServerStatus/list", params, 15_000);
      const list = Array.isArray(res?.data) ? res.data : (Array.isArray(res?.servers) ? res.servers : []);
      for (const s of list) if (s && typeof s.name === "string") collected.push(s);
      const next = typeof res?.nextCursor === "string" && res.nextCursor.trim() ? res.nextCursor.trim() : "";
      if (!next || seenCursors.has(next)) break;
      seenCursors.add(next);
      cursor = next;
    }
    const now = Date.now();
    const fullScan = !serverName && !threadId;
    const seenNames = new Set();
    for (const s of collected) {
      seenNames.add(s.name);
      const rawErr = s.toolsError || s.error || "";
      const redactedErr = rawErr ? redactSecrets(String(rawErr)) : null;
      const status = normalizeMcpRuntimeStatus(s.runtimeStatus ?? s.status, redactedErr || "");
      servers.set(s.name, {
        name: s.name,
        status,
        tools: normalizeMcpToolsList(s.tools),
        authStatus: s.authStatus ?? null,
        error: redactedErr,
        ...(threadId ? { threadId: String(threadId) } : {}),
        ...(environmentId ? { environmentId: String(environmentId) } : {}),
        updatedAt: now,
      });
    }
    if (fullScan) {
      for (const k of [...servers.keys()]) if (!seenNames.has(k)) servers.delete(k);
    }
    lastRefreshAt = now;
    return { servers: [...servers.values()], updatedAt: now };
  };

  const reload = async (client) => {
    if (!client || typeof client.request !== "function") throw new TypeError("MCP reload requires codex client");
    await client.request("config/mcpServer/reload", null, 15_000);
    return listOnDemand(client);
  };

  const startOAuthLogin = async (client, { name, scopes = null, timeoutSecs = 180, threadId = null } = {}) => {
    if (!client || !name) throw new TypeError("MCP OAuth login requires client and server name");
    const params = { name: String(name), timeoutSecs };
    if (Array.isArray(scopes) && scopes.length) params.scopes = scopes;
    if (threadId) params.threadId = String(threadId);
    return client.request("mcpServer/oauth/login", params, 20_000);
  };

  const handleNotification = (method, params = {}) => {
    const m = String(method || "");
    if (m === "mcpServer/startupStatus/updated" && params?.name) {
      const prev = servers.get(params.name) || { name: params.name, tools: [] };
      servers.set(params.name, {
        ...prev,
        status: String(params.status || prev.status || "unknown"),
        error: params.error ? redactSecrets(String(params.error)) : null,
        durationMs: Number(params.durationMs) || 0,
        updatedAt: Date.now(),
      });
      return true;
    }
    if (m === "mcpServer/oauthLogin/completed" && params?.name) {
      const prev = servers.get(params.name) || { name: params.name, tools: [] };
      servers.set(params.name, {
        ...prev,
        authStatus: params.success ? "authenticated" : "failed",
        error: params.error ? redactSecrets(String(params.error)) : null,
        updatedAt: Date.now(),
      });
      return true;
    }
    return false;
  };

  return {
    listOnDemand,
    reload,
    startOAuthLogin,
    handleNotification,
    getCachedStatus: () => ({ servers: [...servers.values()], lastRefreshAt }),
    clearCache: () => { servers.clear(); lastRefreshAt = 0; },
  };
}

// ── 2. Skills 发现（.agents/skills & $CODEX_HOME/skills，严格去重） ──

function parseFrontmatter(text) {
  const m = String(text || "").match(/^---\r?\n([\s\S]{1,8192}?)\r?\n---/);
  if (!m) return {};
  const meta = {};
  for (const line of m[1].split(/\r?\n/)) {
    const kv = line.match(/^\s*([A-Za-z0-9_-]+)\s*:\s*(.+?)\s*$/);
    if (!kv) continue;
    meta[kv[1]] = kv[2].replace(/^["']|["']$/g, "");
  }
  return meta;
}

function scanSkillsInDir(dir, scope, outMap) {
  let entries;
  try { entries = fs.readdirSync(dir, { withFileTypes: true }); }
  catch { /* 技能目录不存在时跳过 */ return; }
  for (const e of entries) {
    if (e.name.startsWith(".") && e.name !== ".system") continue;
    const sub = path.join(dir, e.name);
    if (e.name === ".system" && e.isDirectory()) {
      scanSkillsInDir(sub, "system", outMap);
      continue;
    }
    let isDir = e.isDirectory();
    if (e.isSymbolicLink()) {
      try { isDir = fs.statSync(sub).isDirectory(); } catch { /* 悬空软链跳过 */ continue; }
    }
    if (!isDir) continue;
    const skillMd = path.join(sub, "SKILL.md");
    let st;
    try { st = fs.lstatSync(skillMd); } catch { /* 子目录无 SKILL.md 跳过 */ continue; }
    // 安全红线（03-C §1.1）：跳过软链接 SKILL.md 文件
    if (st.isSymbolicLink() || !st.isFile() || st.size > 256 * 1024) continue;
    let raw = "";
    try { raw = fs.readFileSync(skillMd, "utf8"); } catch { /* 读取失败跳过 */ continue; }
    const fm = parseFrontmatter(raw);
    const name = String(fm.name || e.name).trim();
    if (!name || outMap.has(name)) continue;

    let allowImplicitInvocation = true;
    const openaiYaml = path.join(sub, "agents", "openai.yaml");
    try {
      const yst = fs.lstatSync(openaiYaml);
      if (!yst.isSymbolicLink() && yst.isFile() && yst.size <= 32 * 1024) {
        const ytxt = fs.readFileSync(openaiYaml, "utf8");
        if (/allow_implicit_invocation\s*:\s*false/i.test(ytxt)) allowImplicitInvocation = false;
      }
    } catch { /* 无 agents/openai.yaml 属于正常默认 */ }

    outMap.set(name, {
      name,
      description: String(fm.description || "").trim(),
      scope,
      dir: sub,
      skillFile: skillMd,
      allowImplicitInvocation,
    });
  }
}

/** 扫描并按 Repo > User > System 优先级去重发现 Skills */
export function discoverCodexSkills({
  cwd = "",
  repoRoot = "",
  userHome = CFG.home,
  codexHome = process.env.CODEX_HOME || path.join(CFG.home, ".codex"),
} = {}) {
  const found = new Map();
  // 1. Repo 级：从 cwd 向上至 repoRoot（含）扫描 .agents/skills
  if (cwd) {
    let cur = path.resolve(cwd);
    const stopAt = repoRoot ? path.resolve(repoRoot) : cur;
    for (let depth = 0; depth < 12; depth++) {
      scanSkillsInDir(path.join(cur, ".agents", "skills"), "repo", found);
      if (cur === stopAt) break;
      const parent = path.dirname(cur);
      if (parent === cur) break;
      cur = parent;
    }
  }
  // 2. User 级：$HOME/.agents/skills
  if (userHome) scanSkillsInDir(path.join(path.resolve(userHome), ".agents", "skills"), "user", found);
  // 3. System 级：$CODEX_HOME/skills 及 .system
  if (codexHome) scanSkillsInDir(path.join(path.resolve(codexHome), "skills"), "system", found);
  return [...found.values()];
}

// ── 3. Subagents 活跃态追踪与级联安全停止 ────────────────────────────

export function createSubagentTracker() {
  const agents = new Map(); // childThreadId -> record

  const upsert = (rec = {}) => {
    const id = String(rec.threadId || rec.id || "").trim();
    if (!id) return null;
    const prev = agents.get(id) || {};
    const next = {
      id,
      threadId: id,
      parentThreadId: String(rec.parentThreadId ?? prev.parentThreadId ?? ""),
      role: String(rec.role ?? rec.agentRole ?? prev.role ?? "subagent"),
      nickname: String(rec.nickname ?? rec.agentNickname ?? prev.nickname ?? ""),
      status: String(rec.status ?? prev.status ?? "running"),
      canAcceptDirectInput: rec.canAcceptDirectInput === true,
      updatedAt: Date.now(),
    };
    agents.set(id, next);
    return next;
  };

  const listActive = (parentThreadId = null) => {
    const pid = parentThreadId ? String(parentThreadId) : null;
    return [...agents.values()].filter((a) => a.status === "running" && (!pid || a.parentThreadId === pid));
  };

  /** 安全级联停止：递归后序先中断最深叶子子代理再中断父线程，未获确认时不虚标 stopped（规避 #42032 / #57863） */
  const stopSubtree = async (client, parentThreadId, { activeTurnByThread = null, timeoutMs = 5000 } = {}) => {
    const pid = String(parentThreadId || "");
    const stopped = [];
    const unconfirmed = [];
    const visited = new Set();
    const collectPostOrder = (rootId) => {
      if (!rootId || visited.has(rootId)) return [];
      visited.add(rootId);
      const out = [];
      for (const child of listActive(rootId)) {
        out.push(...collectPostOrder(child.threadId));
        out.push(child);
      }
      return out;
    };
    const descendants = collectPostOrder(pid);
    for (const child of descendants) {
      let confirmed = false;
      const turnId = activeTurnByThread?.get?.(child.threadId) || null;
      if (client && typeof client.turnInterrupt === "function" && turnId) {
        try {
          await client.turnInterrupt({ threadId: child.threadId, turnId }, timeoutMs);
          confirmed = true;
        } catch { /* 子线程中断失败或超时，保持 stopping 不虚标 stopped */ }
      }
      child.status = confirmed ? "stopped" : "stopping";
      child.updatedAt = Date.now();
      if (confirmed) stopped.push(child.threadId);
      else unconfirmed.push(child.threadId);
    }
    if (client && pid && activeTurnByThread?.get?.(pid)) {
      try { await client.turnInterrupt({ threadId: pid, turnId: activeTurnByThread.get(pid) }, timeoutMs); }
      catch { /* 父线程已结束或超时忽略 */ }
    }
    return { parentThreadId: pid, stoppedChildren: stopped, unconfirmedChildren: unconfirmed };
  };

  return {
    upsert,
    markDone: (threadId, status = "completed") => {
      const a = agents.get(String(threadId || ""));
      if (!a) return false;
      a.status = status;
      a.updatedAt = Date.now();
      return true;
    },
    listActive,
    listAll: () => [...agents.values()],
    stopSubtree,
    purgeThread: (parentThreadId) => {
      const pid = String(parentThreadId || "");
      for (const [k, v] of [...agents.entries()]) {
        if (k === pid || v.parentThreadId === pid) agents.delete(k);
      }
    },
  };
}

// ── 4. backgroundTerminals 四步联清 ──────────────────────────────────

/**
 * 后台终端四步联清（stop → SIGTERM → SIGKILL by CCAPP_RUN_ID → state purge）：
 * 绝不误杀 nodump=1 常驻 Daemon。
 */
export async function cleanupBackgroundTerminals({
  client = null,
  threadId = "",
  processId = null,
  runId = "",
  daemonPids = null,
  excludePids = null,
  sinceTicks = null,
  requireRunMark = undefined,
  killProcessGroups = true,
  procDir = "/proc",
  signalFn = (pid, sig) => process.kill(pid, sig),
  isAliveFn = isPidAlive,
  graceMs = 300,
  onStatePurge = null,
} = {}) {
  const report = {
    threadId: String(threadId || ""),
    step1RpcStopped: false,
    step2SigtermPids: [],
    step3SigkillPids: [],
    step4StatePurged: false,
  };

  // Step 1: stop via app-server RPC (terminate single processId or clean whole thread)
  if (client && typeof client.request === "function" && threadId) {
    try {
      if (processId) {
        await client.request("thread/backgroundTerminals/terminate", { threadId: String(threadId), processId: String(processId) }, 5000);
      } else {
        await client.request("thread/backgroundTerminals/clean", { threadId: String(threadId) }, 5000);
      }
      report.step1RpcStopped = true;
    } catch { /* RPC 不可用或已退出时继续后续 POSIX 清理 */ }
  }

  const protectedDaemonPids = new Set(daemonPids || DEFAULT_CODEX_POOL.getDaemonPids());
  if (Number.isInteger(client?.pid) && client.pid > 1) protectedDaemonPids.add(client.pid);
  const effRequireRunMark = requireRunMark !== undefined ? Boolean(requireRunMark) : procDir === "/proc";

  // Step 2: SIGTERM by CCAPP_RUN_ID
  if (runId) {
    const killOpts = {
      daemonPids: protectedDaemonPids,
      ...(excludePids ? { excludePids } : {}),
      ...(sinceTicks != null ? { sinceTicks } : {}),
      requireRunMark: effRequireRunMark,
      killProcessGroups,
      procDir,
      signalFn,
    };
    const rTerm = killRunChildren(runId, { ...killOpts, signal: "SIGTERM" });
    report.step2SigtermPids = rTerm.killedPids;

    // Step 3: grace wait -> SIGKILL survivors by CCAPP_RUN_ID
    if (rTerm.killedPids.length > 0 && graceMs > 0) {
      await sleep(Math.min(graceMs, 2000));
    }
    const stillAlive = rTerm.killedPids.filter((pid) => isAliveFn(pid));
    if (stillAlive.length > 0 || (rTerm.killedPids.length === 0 && graceMs === 0)) {
      const rKill = killRunChildren(runId, { ...killOpts, signal: "SIGKILL" });
      report.step3SigkillPids = rKill.killedPids;
    }
  }

  // Step 4: state purge
  const sess = threadId ? DEFAULT_CODEX_POOL.sessions.get(String(threadId)) : null;
  if (sess?.bgTasks) {
    if (processId) sess.bgTasks.delete(String(processId));
    else sess.bgTasks.clear();
  }
  try { onStatePurge?.(report.threadId, processId); } catch { /* 状态清理回调异常忽略 */ }
  report.step4StatePurged = true;
  return report;
}

// ── 5. Plan Mode 透传与状态标记 ──────────────────────────────────────

export function buildCollaborationModeParams({
  planMode = false,
  model = "",
  reasoningEffort = "",
  developerInstructions = null,
  planInstructions = "",
} = {}) {
  const m = String(model || "").trim();
  if (!m) return null;
  const baseInst = typeof developerInstructions === "string" && developerInstructions.trim()
    ? developerInstructions.trim()
    : null;
  const extraPlan = planMode && typeof planInstructions === "string" && planInstructions.trim()
    ? planInstructions.trim()
    : "";
  const resolvedInst = baseInst && extraPlan
    ? `${baseInst}\n\n${extraPlan}`
    : (baseInst || (extraPlan || null));
  const settings = { model: m, developer_instructions: resolvedInst };
  if (reasoningEffort) settings.reasoning_effort = String(reasoningEffort);
  return { mode: planMode ? "plan" : "default", settings };
}

export function createPlanModeState(initialActive = false) {
  return { active: Boolean(initialActive), explanation: null, steps: [], markdown: "", blockingQuestion: null };
}

export function applyPlanEvent(planState, event = {}) {
  if (!planState || !event) return planState;
  if (event.type === "plan_steps") {
    planState.explanation = event.explanation ?? planState.explanation;
    if (Array.isArray(event.plan)) planState.steps = event.plan;
  } else if (event.type === "plan_delta" && typeof event.text === "string") {
    planState.markdown += event.text;
  } else if (event.type === "plan" && typeof event.text === "string") {
    planState.markdown = event.text;
  } else if (event.type === "plan_mode") {
    planState.active = Boolean(event.active);
  }
  return planState;
}

const MAX_PERSISTED_PLAN_THREADS = 200;

function resolveThreadPlanStateFile(stateFile = "") {
  const explicit = String(stateFile || "").trim();
  if (explicit) return path.resolve(explicit);
  return path.join(CFG.home, ".cache", "codex-thread-plan-modes.json");
}

function readThreadPlanMap(filePath) {
  try {
    const st = fs.lstatSync(filePath);
    if (st.isSymbolicLink() || !st.isFile() || st.size > 128 * 1024) return {};
    const parsed = JSON.parse(fs.readFileSync(filePath, "utf8"));
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : {};
  } catch { /* 状态文件尚未创建或不可读时返回空表 */ return {}; }
}

function writeThreadPlanMap(filePath, map) {
  let tmp = "";
  try {
    fs.mkdirSync(path.dirname(filePath), { recursive: true });
    try { if (fs.lstatSync(filePath).isSymbolicLink()) return false; } catch { /* 目标尚不存在 */ }
    const entries = Object.entries(map)
      .filter(([k, v]) => typeof k === "string" && k.trim() && Number.isFinite(Number(v)) && Number(v) > 0)
      .sort((a, b) => Number(b[1]) - Number(a[1]))
      .slice(0, MAX_PERSISTED_PLAN_THREADS);
    const trimmed = Object.fromEntries(entries);
    tmp = `${filePath}.tmp-${process.pid}-${crypto.randomBytes(4).toString("hex")}`;
    fs.writeFileSync(tmp, JSON.stringify(trimmed) + "\n", { mode: 0o600 });
    fs.renameSync(tmp, filePath);
    return true;
  } catch {
    if (tmp) { try { fs.unlinkSync(tmp); } catch { /* 清理失败忽略 */ } }
    return false;
  }
}

/** 读取跨分片回收/重启持久化的线程 Plan Mode 状态（仅记录当前处于 plan 态的线程） */
export function getPersistedThreadPlanMode(threadId, { stateFile = "" } = {}) {
  const tid = String(threadId || "").trim();
  if (!tid) return false;
  const map = readThreadPlanMap(resolveThreadPlanStateFile(stateFile));
  return Object.prototype.hasOwnProperty.call(map, tid) && Boolean(map[tid]);
}

/** 持久化线程进入/退出 Plan Mode 状态；仅在发生实际状态变更时落盘，避免普通回合额外写 IO */
export function setPersistedThreadPlanMode(threadId, active, { stateFile = "" } = {}) {
  const tid = String(threadId || "").trim();
  if (!tid) return false;
  const filePath = resolveThreadPlanStateFile(stateFile);
  const map = readThreadPlanMap(filePath);
  if (active) {
    map[tid] = Date.now();
    return writeThreadPlanMap(filePath, map);
  }
  if (!Object.prototype.hasOwnProperty.call(map, tid)) return true;
  delete map[tid];
  return writeThreadPlanMap(filePath, map);
}
