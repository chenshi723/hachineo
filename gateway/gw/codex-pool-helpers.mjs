// ─────────────────────────────────────────────────────────────────────
//  codex-pool-helpers.mjs —— Codex 分片进程池常量、启动环境与会话检索辅助（L1）
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, PREFIX, log } from "./config.mjs";
import { buildHardenedGitEnv } from "./codex-guard.mjs";
import { expandAndroidDataAliases } from "./codex-guard-rules.mjs";
import { codexNetTunnelEnv, ensureCodexNetTunnel } from "./codex-tunnel.mjs";
import { resolveMergedCrossPkgEnv } from "./comp-compat.mjs";
import { applyLoaderBinEnv } from "./loader-bin.mjs";

export const CODEX_SHARD_STATES = Object.freeze({ COLD: "COLD", STARTING: "STARTING", READY: "READY", BUSY: "BUSY", CLOSING: "CLOSING" });
export const DEFAULT_MAX_POOL_SIZE = 4;
export const DEFAULT_MAX_BURST_POOL_SIZE = 12;
export const DEFAULT_IDLE_TTL_MS = 180_000;
export const DEFAULT_MAINTENANCE_MS = 30_000;
export const DEFAULT_LOGIN_PIN_TTL_MS = 10 * 60_000;

const TRIM_LEVELS = { running_moderate: 5, running_low: 10, running_critical: 15, critical: 15, ui_hidden: 20, background: 40, moderate: 60, complete: 80 };

export const normSid = (v) => (typeof v === "string" ? v.trim() : "");
export const permRank = (m) => ({ bypassPermissions: 4, auto: 3, acceptEdits: 2, default: 1, dontAsk: 0, plan: 0 }[m] ?? 1);
export const isPermDowngrade = (prev, next) => permRank(next) < permRank(prev) || (next !== prev && permRank(next) === 0);
export const isLogoutReason = (r) => r === "logout" || r === "logout_finalize";
export const isLogoutEvict = (s, r = "") => Boolean(isLogoutReason(r) || isLogoutReason(s?.evictReason) || s?.logoutEvicted);

export function purgeShardAuthFile(s) {
  const h = s?.dirs?.codexHome;
  if (!h) return;
  try { fs.rmSync(path.join(h, "auth.json"), { force: true }); } catch { /* 清理登出分片 auth.json 失败忽略 */ }
}

export function isShardPinned(s, now) {
  const loginPinned = Boolean(s && (Number(s.activeLoginCount) || 0) > 0 && now < (Number(s.loginPinnedUntil) || 0));
  return !!(
    s && (s.state === CODEX_SHARD_STATES.BUSY || s.state === CODEX_SHARD_STATES.STARTING
      || s.activeTurnCount > 0 || s.pendingApprovalCount > 0 || s.inFlightRpcCount > 0 || loginPinned)
  );
}

export function resolveTrimMemoryLevel(level) {
  const key = typeof level === "string" ? level.trim().toLowerCase() : "";
  return Object.hasOwn(TRIM_LEVELS, key) ? TRIM_LEVELS[key] : (Number(level) || 0);
}

export function createShardEntry({
  slotInfo, dirs, isOAuth, epoch, desiredFp, effectiveCatalogHash, catalogSlugs,
  reqSessionId, reqUnattended, opts, now,
}) {
  return {
    ...slotInfo,
    cwd: opts.cwd ? path.resolve(opts.cwd) : "",
    dirs,
    isOAuthShard: isOAuth,
    authListenerAttached: Boolean(opts.authListenerAttached),
    defaultOnNotification: opts.onNotification || opts.clientOptions?.onNotification || null,
    configFingerprint: desiredFp,
    modelCatalogJson: opts.modelCatalogJson ? path.resolve(opts.modelCatalogJson) : "",
    catalogHash: effectiveCatalogHash, catalogSlugs, loadedThreads: new Map(), epoch,
    state: CODEX_SHARD_STATES.STARTING, client: null,
    activeTurnCount: 0, activeSessionId: reqUnattended ? "" : reqSessionId, activeUnattended: reqUnattended,
    pendingApprovalCount: 0, inFlightRpcCount: 0, activeLoginCount: 0, loginPinnedUntil: 0,
    logoutEvicted: false, forceCloseOnRelease: false, evictOnRelease: false, evictReason: "",
    permMode: opts.permMode || "default", lastUsedAt: now, createdAt: now, startingPromise: null, poolOnClose: null,
  };
}

export async function buildShardLaunchEnv({ useNetTunnel, opts = {} }) {
  const effectivePrefix = opts.prefix ?? PREFIX;
  const baseEnv = opts.baseEnv || process.env;
  let tunnelEnv = {};
  if (useNetTunnel) {
    try { tunnelEnv = codexNetTunnelEnv(await ensureCodexNetTunnel()); }
    catch (err) { log(`[codex-pool] 本地 CONNECT 隧道启动失败，回退直连: ${err?.message || err}`); }
    const caPath = effectivePrefix ? path.join(effectivePrefix, "etc", "tls", "cert.pem") : "";
    if (caPath && !baseEnv.SSL_CERT_FILE && fs.existsSync(caPath)) tunnelEnv = { ...tunnelEnv, SSL_CERT_FILE: caPath };
  }
  const optEnv = opts.clientOptions?.env || {};
  const mergedEnv = { ...tunnelEnv, ...optEnv };
  if (!Object.prototype.hasOwnProperty.call(optEnv, "CCAPP_RUN")) mergedEnv.CCAPP_RUN = "1";
  if (!Object.prototype.hasOwnProperty.call(optEnv, "CCAPP_ENGINE")) mergedEnv.CCAPP_ENGINE = "codex";
  const candidateEnv = { ...baseEnv, ...mergedEnv };
  const envReport = effectivePrefix ? resolveMergedCrossPkgEnv(effectivePrefix, candidateEnv, { appPkg: opts.appPkg || "", baseEnv, overlayEnv: mergedEnv }) : { applied: {}, ownership: {}, diagnostics: [] };
  const shellEnv = buildHardenedGitEnv(candidateEnv, { trusted: Boolean(opts.trusted) });
  if (opts.runId) shellEnv.CCAPP_RUN_ID = String(opts.runId);
  if (applyLoaderBinEnv(shellEnv, { preserveExplicitShell: Boolean(opts.clientOptions?.shell) })) {
    Object.assign(mergedEnv, { CCAPP_LOADER_BIN: shellEnv.CCAPP_LOADER_BIN, CCAPP_SHELL: shellEnv.CCAPP_SHELL, SHELL: shellEnv.SHELL, PATH: shellEnv.PATH });
  }
  return { mergedEnv, shellEnv, envDiagnostics: envReport.diagnostics, envOwnership: envReport.ownership };
}

/** 严格按活跃独占分片解析特权见证 sessionId（严禁扫描 sessions 串会话，无人值守恒返 null） */
export function findSessionForPid(shards, anc, top, isPidAliveFn) {
  const targetPid = top === undefined ? Number(anc) : Number(anc === process.pid ? top : anc);
  if (!Number.isInteger(targetPid) || targetPid <= 1) return null;
  for (const shard of shards.values()) {
    if (shard.state === CODEX_SHARD_STATES.CLOSING) continue;
    if (shard.activeTurnCount <= 0 || shard.activeUnattended || shard.unattended) continue;
    if (!shard.activeSessionId) continue;
    const pid = shard.client?.pid;
    if (pid !== targetPid) continue;
    const alive = typeof shard.client?.isAlive === "function" ? shard.client.isAlive() : isPidAliveFn(pid);
    if (!alive) continue;
    return shard.activeSessionId;
  }
  return null;
}

export function collectPoolBg(sessions, sid) {
  if (sid) return [...(sessions.get(String(sid))?.bgTasks?.values() || [])];
  const out = {};
  for (const [k, v] of sessions) if (v.bgTasks?.size) out[k] = [...v.bgTasks.values()];
  return out;
}

export function collectLiveAgentIds(sessions, sid) {
  const out = new Set();
  for (const a of sessions.get(String(sid || ""))?.agents?.values() || []) if (a?.status === "running" && a.id) out.add(String(a.id));
  return out;
}

export function collectActiveOriginRuns(sessions) {
  const out = [];
  for (const sess of sessions.values()) {
    if (sess.originRunId && sess.shard?.client?.isAlive()) out.push([sess.originRunId, sess.originStart ?? null]);
  }
  return out;
}

/** 读取 /proc/<pid>/stat 基础字段；不可读或格式异常返回 null */
export function readProcStat(pid, procDir = "/proc") {
  try {
    const s = fs.readFileSync(path.join(procDir, String(pid), "stat"), "utf8");
    const rp = s.lastIndexOf(")");
    if (rp < 0) return null;
    const f = s.slice(rp + 2).split(" ");
    const startRaw = f.length > 19 ? f[19] : "";
    const start = startRaw !== "" ? +startRaw : NaN;
    return { state: f[0] || "", ppid: +f[1] || 0, pgid: +f[2] || 0, start, startStr: startRaw };
  } catch { /* 无 stat 或已退 */ return null; }
}

/** 收集受保护 PID 与 PGID（含当前进程 64 跳祖先链与无条件自保护 PGID，防 PR_SET_DUMPABLE=0 下误杀常驻进程组） */
export function collectProtectedProcs(seedLists = [], procDir = "/proc") {
  const protectedPids = new Set([process.pid]);
  const protectedPgids = new Set();
  const addProt = (p) => {
    if (!Number.isInteger(p) || p <= 1) return null;
    protectedPids.add(p);
    protectedPgids.add(p);
    const st = readProcStat(p, procDir);
    if (st && st.pgid > 1) protectedPgids.add(st.pgid);
    return st;
  };
  for (let p = process.pid, i = 0; p > 1 && i < 64; i++) {
    const st = addProt(p);
    if (!st) break;
    p = st.ppid;
  }
  for (const list of seedLists) {
    for (const p of list || []) addProt(p);
  }
  return { protectedPids, protectedPgids };
}

/** 扫描 /proc/<pid>/environ 匹配 CCAPP_RUN_ID=<runId> 精准终止单 Run 子进程树（含子孙与安全进程组，绝不误伤 Daemon） */
export function killRunChildren(runId, {
  signal = "SIGTERM", daemonPids = null, excludePids = null, sinceTicks = null,
  requireRunMark = false, killProcessGroups = true, procDir = "/proc",
  signalFn = (pid, sig) => process.kill(pid, sig),
} = {}) {
  const target = String(runId || "").trim();
  if (!target) return { matchedPids: [], killedPids: [], skippedDaemonPids: [] };
  const needle = `CCAPP_RUN_ID=${target}`;
  const { protectedPids, protectedPgids } = collectProtectedProcs([daemonPids, excludePids], procDir);

  const matchedPids = [], killedPids = [], skippedDaemonPids = [], victims = [];
  let entries = [];
  try { entries = fs.readdirSync(procDir); } catch { /* 非 Linux / /proc 不可读 */ return { matchedPids, killedPids, skippedDaemonPids }; }
  for (const name of entries) {
    if (!/^\d+$/.test(name)) continue;
    const pid = +name;
    if (pid <= 1 || pid === process.pid) continue;
    let envRaw;
    try { envRaw = fs.readFileSync(path.join(procDir, name, "environ"), "utf8"); } catch { /* 已退或不可读 */ continue; }
    const parts = envRaw.split("\0");
    if (!parts.includes(needle) || (requireRunMark && !parts.includes("CCAPP_RUN=1"))) continue;
    if (sinceTicks != null) {
      const st = readProcStat(pid, procDir);
      if (!st || !Number.isFinite(st.start) || st.start < +sinceTicks) continue;
    }
    matchedPids.push(pid);
    if (protectedPids.has(pid)) { skippedDaemonPids.push(pid); continue; }
    victims.push(pid);
  }
  if (!victims.length) return { matchedPids, killedPids, skippedDaemonPids };
  const kidsMap = new Map(), statCache = new Map(), allTargets = new Set(), seen = new Set(victims), stack = [...victims], hitPgids = new Set();
  for (const name of entries) {
    if (!/^\d+$/.test(name)) continue;
    const p = +name, st = readProcStat(p, procDir);
    if (!st) continue;
    statCache.set(p, st);
    if (st.ppid > 0) (kidsMap.get(st.ppid) || kidsMap.set(st.ppid, []).get(st.ppid)).push(p);
  }
  while (stack.length) {
    const cur = stack.pop();
    if (protectedPids.has(cur)) continue;
    allTargets.add(cur);
    for (const k of kidsMap.get(cur) || []) if (!seen.has(k)) { seen.add(k); stack.push(k); }
  }
  for (const pid of allTargets) {
    const st = statCache.get(pid);
    if (killProcessGroups && st && st.pgid > 1 && !protectedPgids.has(st.pgid) && !hitPgids.has(st.pgid)) {
      hitPgids.add(st.pgid);
      try { signalFn(-st.pgid, signal); } catch { /* 进程组已退 */ }
    }
    try { signalFn(pid, signal); killedPids.push(pid); } catch { /* 子进程已退 */ }
  }
  return { matchedPids, killedPids, skippedDaemonPids };
}

export function matchesAuthSelector(shard, selector) {
  if (!shard) return false;
  if (selector == null || selector === "") return true;
  if (typeof selector === "string") return !selector.trim() || shard.authIdentity === selector.trim();
  if (typeof selector !== "object") return false;
  if ((selector.oauthOnly && !shard.isOAuthShard) || (selector.excludeOAuth && shard.isOAuthShard)) return false;
  const pk = selector.providerKey ? String(selector.providerKey).trim() : "";
  if (pk && shard.providerKey !== pk && !String(shard.authIdentity || "").startsWith(`apikey:${pk}`)) return false;
  const ai = selector.authIdentity ? String(selector.authIdentity).trim() : "";
  return !ai || shard.authIdentity === ai;
}

const MAX_INSTRUCTION_FILE_BYTES = 256 * 1024, MAX_PROMPT_DIGEST_FILES = 64, MAX_PROMPT_FILE_BYTES = 68 * 1024;
function isRealUnderUserHome(realPath, realUserHome) {
  const ra = expandAndroidDataAliases(realPath), ha = expandAndroidDataAliases(realUserHome);
  return ra.some((r) => ha.some((h) => r === h || r.startsWith(h + path.sep)));
}

/** 判断两个目录路径是否指向同一目录（归一化路径、Android /data/user/0 ↔ /data/data 别名、stat inode 与 realpath 四重校验） */
export function isSameDirOrAlias(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const rawA = a.trim();
  const rawB = b.trim();
  if (!rawA || !rawB) return false;
  const norm = (p) => path.resolve(p).replace(/\/+$/, "") || "/";
  const normA = norm(rawA);
  const normB = norm(rawB);
  if (normA === normB) return true;
  const aliasesA = expandAndroidDataAliases(normA);
  const aliasesB = expandAndroidDataAliases(normB);
  if (aliasesA.some((x) => aliasesB.includes(x))) return true;
  try {
    const sa = fs.statSync(normA);
    const sb = fs.statSync(normB);
    if (sa.dev === sb.dev && sa.ino === sb.ino) return true;
  } catch { /* 任一路径尚不存在或不可访问时继续尝试 realpath 校验 */ }
  try {
    const realA = norm(fs.realpathSync(normA));
    const realB = norm(fs.realpathSync(normB));
    if (realA === realB) return true;
    const realAliasesA = expandAndroidDataAliases(realA);
    const realAliasesB = expandAndroidDataAliases(realB);
    if (realAliasesA.some((x) => realAliasesB.includes(x))) return true;
  } catch { /* 无法解析 realpath 时按不同路径处理 */ }
  return false;
}

function backupRealTarget(dst) {
  const backup = `${dst}.backup-${Date.now()}-${crypto.randomBytes(3).toString("hex")}`;
  fs.renameSync(dst, backup);
  return backup;
}

function linkSharedUserEntries(userHome, targetCodexHome, names, kind) {
  if (isSameDirOrAlias(targetCodexHome, userHome)) return;
  let realUserHome = "";
  try { realUserHome = fs.realpathSync(userHome); } catch { /* 用户主目录不存在时跳过 */ return; }
  for (const name of names) {
    const src = path.join(userHome, name), dst = path.join(targetCodexHome, name);
    let validRealSrc = "";
    try {
      const lst = fs.lstatSync(src);
      if (kind === "dir") {
        if (!lst.isSymbolicLink() && lst.isDirectory()) {
          const real = fs.realpathSync(src);
          if (isRealUnderUserHome(real, realUserHome)) validRealSrc = real;
        }
      } else {
        const real = fs.realpathSync(src);
        if (isRealUnderUserHome(real, realUserHome) && !lst.isDirectory() && fs.statSync(real).isFile()) validRealSrc = real;
      }
    } catch { /* 用户未创建该条目 */ }
    if (!validRealSrc) {
      try { if (fs.lstatSync(dst).isSymbolicLink()) fs.unlinkSync(dst); } catch { /* 目标不存在无需清理 */ }
      continue;
    }
    try {
      let dstSt = null;
      try { dstSt = fs.lstatSync(dst); } catch { /* 目标尚不存在 */ }
      if (dstSt) {
        if (dstSt.isSymbolicLink()) {
          const cur = path.resolve(path.dirname(dst), fs.readlinkSync(dst));
          if (cur === path.resolve(validRealSrc) || isSameDirOrAlias(cur, validRealSrc)) continue;
          fs.unlinkSync(dst);
        } else backupRealTarget(dst);
      }
      fs.symlinkSync(validRealSrc, dst, kind);
    } catch { /* 软链全局共享条目失败不阻断冷启 */ }
  }
}

/** 将用户全局 ~/.codex/AGENTS.md 与 AGENTS.override.md 安全软链入分片 CODEX_HOME（防软链逃逸，绝不删除真实文件） */
export function linkSharedUserAgents(userHome, targetCodexHome) {
  linkSharedUserEntries(userHome, targetCodexHome, ["AGENTS.md", "AGENTS.override.md"], "file");
}

/** 将用户全局 ~/.codex/prompts 与 commands 安全软链入分片 CODEX_HOME（防软链逃逸，绝不删除真实目录） */
export function linkSharedUserPrompts(userHome, targetCodexHome) {
  linkSharedUserEntries(userHome, targetCodexHome, ["prompts", "commands"], "dir");
}

/** 计算全局与项目级自定义指令（AGENTS.md / prompts / commands）内容指纹，用于触发热分片自动刷新 */
export function computeInstructionFilesDigest(userHome, cwd = "") {
  const h = crypto.createHash("sha256");
  const hashFile = (label, filePath, allowedRoot = "") => {
    h.update(label);
    h.update("\0");
    try {
      const st = fs.lstatSync(filePath);
      if (!st.isSymbolicLink() && st.isFile() && st.size <= MAX_INSTRUCTION_FILE_BYTES) {
        h.update("F:");
        h.update(fs.readFileSync(filePath));
        h.update("\0");
        return;
      }
      if (allowedRoot && st.isSymbolicLink()) {
        const real = fs.realpathSync(filePath);
        if (isRealUnderUserHome(real, allowedRoot)) {
          const rst = fs.statSync(real);
          if (rst.isFile() && rst.size <= MAX_INSTRUCTION_FILE_BYTES) {
            h.update("F:");
            h.update(fs.readFileSync(real));
            h.update("\0");
            return;
          }
        }
      }
    } catch { /* 文件不存在或不可读 */ }
    h.update("-\0");
  };
  const hashMdDir = (label, dirPath) => {
    h.update(label);
    h.update("\0");
    try {
      const dst = fs.lstatSync(dirPath);
      if (!dst.isSymbolicLink() && dst.isDirectory()) {
        const entries = fs.readdirSync(dirPath).filter((f) => f.endsWith(".md")).sort().slice(0, MAX_PROMPT_DIGEST_FILES);
        for (const f of entries) {
          const fp = path.join(dirPath, f);
          try {
            const st = fs.lstatSync(fp);
            if (!st.isSymbolicLink() && st.isFile() && st.size <= MAX_PROMPT_FILE_BYTES) {
              h.update(f);
              h.update(":");
              h.update(fs.readFileSync(fp));
              h.update("\0");
            }
          } catch { /* 跳过不可读条目 */ }
        }
        h.update("D\0");
        return;
      }
    } catch { /* 目录不存在 */ }
    h.update("-\0");
  };

  if (userHome) {
    let realUserHome = "";
    try { realUserHome = fs.realpathSync(userHome); } catch { /* 用户主目录尚未创建 */ }
    hashFile("u:AGENTS.md", path.join(userHome, "AGENTS.md"), realUserHome);
    hashFile("u:AGENTS.override.md", path.join(userHome, "AGENTS.override.md"), realUserHome);
    hashMdDir("u:prompts", path.join(userHome, "prompts"));
    hashMdDir("u:commands", path.join(userHome, "commands"));
  }
  const cleanCwd = typeof cwd === "string" && cwd.trim() ? path.resolve(cwd) : "";
  if (cleanCwd) {
    // 从 cwd 向上遍历祖先目录（至 .git 根 / CFG.workspace / CFG.home，深度上限 128），覆盖上游项目级 AGENTS 发现链
    const ancestors = [];
    const seenAnc = new Set();
    let cur = cleanCwd;
    for (let depth = 0; depth < 128; depth++) {
      if (seenAnc.has(cur)) break;
      seenAnc.add(cur);
      ancestors.push(cur);
      let stop = false;
      try {
        const gitPath = path.join(cur, ".git");
        if (fs.existsSync(gitPath)) stop = true;
      } catch { /* 忽略探测失败 */ }
      if (!stop && CFG.workspace && isSameDirOrAlias(cur, CFG.workspace)) stop = true;
      if (!stop && CFG.home && isSameDirOrAlias(cur, CFG.home)) stop = true;
      if (stop) break;
      const parent = path.dirname(cur);
      if (parent === cur) break;
      cur = parent;
    }
    for (let i = 0; i < ancestors.length; i++) {
      const dir = ancestors[i];
      const tag = i === 0 ? "p" : `p^${i}`;
      hashFile(`${tag}:AGENTS.md`, path.join(dir, "AGENTS.md"));
      hashFile(`${tag}:AGENTS.override.md`, path.join(dir, "AGENTS.override.md"));
    }
    const projCodexDir = path.join(cleanCwd, ".codex");
    let projCodexSafe = false;
    try {
      const pcs = fs.lstatSync(projCodexDir);
      projCodexSafe = !pcs.isSymbolicLink() && pcs.isDirectory();
    } catch { /* 项目 .codex 目录尚未创建 */ }
    if (projCodexSafe) {
      hashFile("p:.codex/AGENTS.md", path.join(projCodexDir, "AGENTS.md"));
      hashFile("p:.codex/AGENTS.override.md", path.join(projCodexDir, "AGENTS.override.md"));
      hashMdDir("p:.codex/commands", path.join(projCodexDir, "commands"));
      hashMdDir("p:.codex/prompts", path.join(projCodexDir, "prompts"));
    } else {
      h.update("p:.codex/AGENTS.md\0-\0p:.codex/AGENTS.override.md\0-\0p:.codex/commands\0-\0p:.codex/prompts\0-\0");
    }
  }
  return h.digest("hex");
}

const MAX_SKILLS_DIGEST_ENTRIES = 256;
const MAX_SKILL_META_BYTES = 32 * 1024;
const MAX_MCP_CREDS_BYTES = 2 << 20;

/** 计算 Skills 发现目录（$CODEX_HOME/skills、$HOME/.agents/skills、祖先 .agents/skills）修订摘要，触发热分片自动感知新增/修改/删除 */
export function computeSkillsDiscoveryDigest(userHome, cwd = "") {
  const h = crypto.createHash("sha256");
  let budget = MAX_SKILLS_DIGEST_ENTRIES;
  const hashSkillRoot = (label, rootDir) => {
    h.update(`R:${label}\0`);
    if (!rootDir || budget <= 0) { h.update("-\0"); return; }
    const scanDir = (dir, prefix) => {
      if (budget <= 0) return;
      let ents;
      try { ents = fs.readdirSync(dir, { withFileTypes: true }); }
      catch { return; }
      ents.sort((a, b) => a.name.localeCompare(b.name));
      for (const e of ents) {
        if (budget <= 0) break;
        if (e.name.startsWith(".") && e.name !== ".system") continue;
        const full = path.join(dir, e.name);
        if (e.name === ".system" && e.isDirectory() && !prefix) {
          scanDir(full, ".system/");
          continue;
        }
        let real = "";
        try {
          real = fs.realpathSync(full);
          if (!fs.statSync(real).isDirectory()) continue;
        } catch { continue; }
        budget--;
        h.update(`S:${prefix}${e.name}=>${real}\0`);
        const md = path.join(real, "SKILL.md");
        try {
          const st = fs.lstatSync(md);
          // 跳过软链 SKILL.md（与 codex-ext / linkSharedSkills 安全红线一致）
          if (!st.isSymbolicLink() && st.isFile() && st.size <= MAX_INSTRUCTION_FILE_BYTES) {
            h.update("M:");
            h.update(fs.readFileSync(md));
            h.update("\0");
          } else {
            h.update("M:SKIP\0");
          }
        } catch { h.update("M:-\0"); }
        const oy = path.join(real, "agents", "openai.yaml");
        try {
          const yst = fs.lstatSync(oy);
          if (!yst.isSymbolicLink() && yst.isFile() && yst.size <= MAX_SKILL_META_BYTES) {
            h.update("Y:");
            h.update(fs.readFileSync(oy));
            h.update("\0");
          }
        } catch { /* 无 agents/openai.yaml 跳过 */ }
      }
    };
    scanDir(rootDir, "");
    h.update("E\0");
  };

  if (userHome) hashSkillRoot("codex", path.join(path.resolve(userHome), "skills"));
  const homeRoot = CFG.home ? path.resolve(CFG.home) : "";
  if (homeRoot) hashSkillRoot("user", path.join(homeRoot, ".agents", "skills"));
  const cleanCwd = typeof cwd === "string" && cwd.trim() ? path.resolve(cwd) : "";
  if (cleanCwd) {
    let cur = cleanCwd;
    for (let depth = 0; depth < 128 && budget > 0; depth++) {
      hashSkillRoot(`repo^${depth}`, path.join(cur, ".agents", "skills"));
      let stop = false;
      try { if (fs.existsSync(path.join(cur, ".git"))) stop = true; } catch { /* gw-lint-allow-empty-catch: 探测上级目录 .git 不可访问时按非仓库根继续 */ }
      if (!stop && CFG.workspace && isSameDirOrAlias(cur, CFG.workspace)) stop = true;
      if (!stop && homeRoot && isSameDirOrAlias(cur, homeRoot)) stop = true;
      if (stop) break;
      const parent = path.dirname(cur);
      if (parent === cur) break;
      cur = parent;
    }
  }
  return h.digest("hex");
}

/** 计算用户全局 MCP OAuth .credentials.json 摘要（只读、拒软链、仅作分片刷新触发信号） */
export function computeMcpCredentialsDigest(userHome) {
  if (!userHome) return "";
  const fp = path.join(path.resolve(userHome), ".credentials.json");
  try {
    const st = fs.lstatSync(fp);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > MAX_MCP_CREDS_BYTES) return "";
    return crypto.createHash("sha256").update(fs.readFileSync(fp)).digest("hex").slice(0, 24);
  } catch { return ""; }
}

/** 计算 model_catalog.json 的规范 SHA-256 哈希（按 slug 排序 + 紧凑 JSON，确保各模块字节级一致） */
export function computeCanonicalCatalogHash(catalogOrText) {
  if (!catalogOrText) return "";
  let obj = null;
  if (typeof catalogOrText === "string") {
    try { obj = JSON.parse(catalogOrText); } catch { /* 非 JSON 回落原文哈希 */ }
  } else if (typeof catalogOrText === "object") {
    obj = catalogOrText;
  }
  if (obj && typeof obj === "object" && Array.isArray(obj.models)) {
    const canonical = {
      ...obj,
      models: [...obj.models].sort((a, b) => String(a?.slug || "").localeCompare(String(b?.slug || ""))),
    };
    return crypto.createHash("sha256").update(JSON.stringify(canonical)).digest("hex");
  }
  const raw = typeof catalogOrText === "string" ? catalogOrText : JSON.stringify(catalogOrText);
  return crypto.createHash("sha256").update(raw).digest("hex");
}

export function collectSessionCloseTargets(sessions, shards, sid) {
  if (!sid) return { found: false, targets: [] };
  const targets = new Set(), sess = sessions?.get?.(sid);
  if (sess) { sessions.delete(sid); if (sess.shard) targets.add(sess.shard); }
  for (const s of shards?.values?.() || []) if (s?.loadedThreads?.has?.(sid)) { s.loadedThreads.delete(sid); targets.add(s); }
  return { found: Boolean(sess || targets.size), targets: [...targets] };
}

export function isClientProcessAlive(c, isPidAliveFn) {
  if (!c) return false;
  if (typeof c.exited === "boolean") {
    if (c.exited) return false;
    return typeof c.isProcessAlive === "function" ? Boolean(c.isProcessAlive()) : (Number.isInteger(c.pid) && c.pid > 1 ? Boolean(isPidAliveFn?.(c.pid)) : true);
  }
  return Boolean(c.isAlive?.() || (Number.isInteger(c.pid) && c.pid > 1 && isPidAliveFn?.(c.pid)));
}
export function createDirLeaseTracker(isAliveFn) {
  const leases = new Map();
  const drop = (lease) => {
    lease.released = true;
    const set = leases.get(lease.dir);
    if (set) { set.delete(lease); if (set.size === 0) leases.delete(lease.dir); }
  };
  const acquire = (dir, entry, { startupActive = false } = {}) => {
    const key = path.resolve(dir), lease = { dir: key, entry, client: null, startupActive: Boolean(startupActive), releasePending: false, released: false };
    let set = leases.get(key);
    if (!set) { set = new Set(); leases.set(key, set); }
    set.add(lease); return lease;
  };
  const release = (lease) => { if (!lease || lease.released) return; if (lease.startupActive) { lease.releasePending = true; return; } drop(lease); };
  const finishStartup = (lease, { shouldRelease = false } = {}) => {
    if (!lease || lease.released) return;
    lease.startupActive = false;
    if ((shouldRelease || lease.releasePending) && (!lease.client || !isAliveFn(lease.client))) drop(lease);
  };
  const isLeased = (dir) => {
    const key = path.resolve(dir), set = leases.get(key);
    if (!set) return false;
    for (const l of [...set]) {
      if (l.released) { set.delete(l); continue; }
      if (l.startupActive || l.entry.state === CODEX_SHARD_STATES.STARTING || (l.client && isAliveFn(l.client))) return true;
      set.delete(l); l.released = true;
    }
    if (set.size === 0) leases.delete(key);
    return false;
  };
  return { leases, acquire, release, finishStartup, isLeased };
}
