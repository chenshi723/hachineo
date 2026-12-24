// ── 双端网关直连联动（Peer Bridge）L1 会话归属注册表 ──
// 对外仅暴露不透明句柄 pc_*，服务端强绑定主体、凭据代次、真实会话号、引擎、模式、项目与预算。
// 禁止认领用户普通会话；用户本地接管、删除、移动、轮换或引擎换会话均立即撤销旧句柄。
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, noCred } from "./config.mjs";
import { PEER_LIMITS } from "./peer-bridge-policy.mjs";
import { writeAtomic } from "./statefile.mjs";

const CONV_ID_RE = /^pc_[0-9a-f]{24}$/;
let loadedPath = "";
let cache = null; // { version: 1, conversations: { [id]: rec } }
// 内存态强撤销墓碑与预算下界：即便磁盘落盘失败，已撤销句柄、真实会话与已消耗轮次也立即在内存生效（fail-closed）
const REVOKED_CONVS = new Set();
const REVOKED_ACTUAL_SIDS = new Set();
const PENDING_TURNS = new Map(); // convId -> Set<taskId>
const TURN_FLOOR = new Map(); // convId -> number
const DURATION_FLOOR = new Map(); // convId -> number
let liveProjectResolver = null;

export function setPeerProjectResolver(fn) {
  liveProjectResolver = typeof fn === "function" ? fn : null;
}

export function verifyPeerEmptyChatDir(targetDir = "") {
  try {
    const realHome = fs.realpathSync(CFG.home);
    let cur = realHome;
    for (const seg of [".cache", "hachineo-peer-empty"]) {
      cur = path.join(cur, seg);
      const lst = fs.lstatSync(cur);
      if (lst.isSymbolicLink() || !lst.isDirectory()) return { ok: false, reason: "peer_chat_dir_invalid" };
    }
    const realDir = fs.realpathSync(cur);
    if (realDir !== cur && !realDir.startsWith(realHome + path.sep)) return { ok: false, reason: "peer_chat_dir_invalid" };
    if (targetDir) {
      const realTarget = fs.realpathSync(targetDir);
      if (realTarget !== realDir) return { ok: false, reason: "peer_chat_dir_invalid" };
    }
    if (fs.readdirSync(realDir).length > 0) return { ok: false, reason: "peer_chat_dir_not_empty" };
    return { ok: true, dir: realDir };
  } catch {
    /* chat 专用空目录不存在、含软链或不可读时 fail-closed */
    return { ok: false, reason: "peer_chat_dir_invalid" };
  }
}

/** 按级创建并校验 chat 专用空目录（祖先无软链、落在 CFG.home 下且确实为空）。 */
export function ensurePeerEmptyChatDir() {
  const realHome = fs.realpathSync(CFG.home);
  let cur = realHome;
  for (const seg of [".cache", "hachineo-peer-empty"]) {
    cur = path.join(cur, seg);
    try {
      const lst = fs.lstatSync(cur);
      if (lst.isSymbolicLink() || !lst.isDirectory()) throw Object.assign(new Error("peer_chat_dir_invalid"), { code: "peer_chat_dir_invalid" });
    } catch (e) {
      if (e?.code !== "ENOENT") throw e;
      fs.mkdirSync(cur, { mode: 0o700 });
    }
  }
  const v = verifyPeerEmptyChatDir(cur);
  if (!v.ok) throw Object.assign(new Error(v.reason), { code: v.reason });
  return v.dir;
}

export function clipResultUtf8(text, maxBytes = PEER_LIMITS.maxResultBytes) {
  const safe = noCred(typeof text === "string" ? text : "");
  const cap = Math.max(0, Number(maxBytes) || 0);
  if (Buffer.byteLength(safe, "utf8") <= cap) return { text: safe, truncated: false };
  let out = "", used = 0;
  for (const ch of safe) {
    const b = Buffer.byteLength(ch, "utf8");
    if (used + b > cap) break;
    out += ch;
    used += b;
  }
  return { text: out, truncated: true };
}

export function buildTaskResponse(task, { offset = 0, limit = PEER_LIMITS.defaultPageLimit } = {}) {
  const full = task.resultText || "";
  const totalChars = full.length;
  let safeOffset = Math.max(0, Math.min(totalChars, Number.isInteger(offset) ? offset : 0));
  if (safeOffset > 0 && safeOffset < totalChars) {
    const c = full.charCodeAt(safeOffset), prev = full.charCodeAt(safeOffset - 1);
    if (c >= 0xdc00 && c <= 0xdfff && prev >= 0xd800 && prev <= 0xdbff) safeOffset -= 1;
  }
  const safeLimit = Math.max(1, Math.min(PEER_LIMITS.maxPageLimit, Number.isInteger(limit) ? limit : PEER_LIMITS.defaultPageLimit));
  let end = Math.min(totalChars, safeOffset + safeLimit);
  // 避免切开 UTF-16 代理对，且保证分页始终前进（limit=1 遇代理对时返回完整 2 码元字符）
  if (end < totalChars && end > safeOffset) {
    const code = full.charCodeAt(end - 1);
    if (code >= 0xd800 && code <= 0xdbff) {
      if (end - 1 > safeOffset) end -= 1;
      else end = Math.min(totalChars, safeOffset + 2);
    }
  }
  const slice = full.slice(safeOffset, end);
  return {
    ok: true, taskId: task.taskId, conversationId: task.conversationId, state: task.state, mode: task.mode,
    errorCode: task.errorCode || null, denied: task.denied || [], deniedTotal: task.deniedTotal || 0, deniedTruncated: Boolean(task.deniedTruncated),
    result: slice, offset: safeOffset, limit: safeLimit, nextOffset: end, totalChars, truncated: Boolean(task.truncated), hasMore: end < totalChars,
    durationMs: task.durationMs || 0, createdAt: task.createdAt, finishedAt: task.finishedAt || null,
  };
}

function effectiveTurns(rec) {
  return Math.max(Number(rec?.turns) || 0, TURN_FLOOR.get(rec?.conversationId) || 0);
}

function effectiveDuration(rec) {
  return Math.max(Number(rec?.totalDurationMs) || 0, DURATION_FLOOR.get(rec?.conversationId) || 0);
}

function pendingTurnCount(cid, excludeTaskId = "") {
  const s = PENDING_TURNS.get(cid);
  if (!s || !s.size) return 0;
  return excludeTaskId && s.has(excludeTaskId) ? s.size - 1 : s.size;
}

function sessionsFilePath() {
  return process.env.CCAPP_PEER_SESSIONS_FILE || path.join(CFG.home, "ccapp-peer-sessions.json");
}

function emptyStore() {
  return { version: 1, conversations: {} };
}

function loadStore() {
  const file = sessionsFilePath();
  if (cache && loadedPath === file) return cache;
  loadedPath = file;
  let st;
  try {
    st = fs.lstatSync(file);
  } catch (e) {
    if (e?.code === "ENOENT") {
      cache = emptyStore();
      return cache;
    }
    /* 文件异常时不自动覆盖，内存中以空表拒绝续聊 */
    cache = emptyStore();
    return cache;
  }
  if (!st.isFile() || st.isSymbolicLink() || st.size > PEER_LIMITS.maxSessionsBytes || (st.mode & 0o077) !== 0) {
    cache = emptyStore();
    return cache;
  }
  try {
    const j = JSON.parse(fs.readFileSync(file, "utf8"));
    if (j && j.version === 1 && j.conversations && typeof j.conversations === "object" && !Array.isArray(j.conversations)) {
      cache = { version: 1, conversations: j.conversations };
      return cache;
    }
  } catch {
    /* 损坏的会话归属文件按空表 fail-closed，绝不放行未登记会话 */
  }
  cache = emptyStore();
  return cache;
}

function persistStore(store, { commitCacheOnFail = false } = {}) {
  const file = sessionsFilePath();
  const entries = Object.entries(store.conversations);
  // 优先淘汰已撤销且最早更新的记录，严禁淘汰任何在途（pending > 0）会话
  if (entries.length > PEER_LIMITS.maxActiveSessions * 4) {
    const droppable = entries
      .filter(([cid]) => pendingTurnCount(cid) === 0)
      .sort((a, b) => {
        if (Boolean(a[1].revoked) !== Boolean(b[1].revoked)) return a[1].revoked ? -1 : 1;
        return (a[1].updatedAt || 0) - (b[1].updatedAt || 0);
      });
    const dropCount = Math.min(droppable.length, entries.length - PEER_LIMITS.maxActiveSessions * 4);
    for (let i = 0; i < dropCount; i++) delete store.conversations[droppable[i][0]];
  }
  const ok = writeAtomic(file, JSON.stringify(store, null, 2) + "\n", { mode: 0o600 });
  if (ok || commitCacheOnFail) {
    cache = store;
    loadedPath = file;
  }
  return ok;
}

function isRecordRevoked(rec) {
  if (!rec) return true;
  if (rec.revoked || rec.state === "revoked") return true;
  if (REVOKED_CONVS.has(rec.conversationId)) return true;
  if (rec.actualSessionId && REVOKED_ACTUAL_SIDS.has(rec.actualSessionId)) return true;
  return false;
}

function markRevoked(rec, reason, now = Date.now()) {
  rec.revoked = true;
  rec.state = "revoked";
  rec.revokedReason = String(reason || "revoked").slice(0, 48);
  rec.updatedAt = now;
  REVOKED_CONVS.add(rec.conversationId);
  if (rec.actualSessionId) REVOKED_ACTUAL_SIDS.add(rec.actualSessionId);
}

export function createPeerConversation({
  principalId, credentialEpoch, authDomainId = "legacy_v1", engine, mode,
  projectId = null, projectRoot = "", projectDev = null, projectIno = null,
}) {
  const store = structuredClone(loadStore());
  const now = Date.now();
  const activeCount = Object.values(store.conversations).filter((r) => !isRecordRevoked(r)).length;
  let evicted = null;
  if (activeCount >= PEER_LIMITS.maxActiveSessions) {
    // 仅淘汰最早的空闲（pending === 0）会话；若全部在途则 fail-closed 拒绝（CE-14）
    const oldestIdle = Object.values(store.conversations)
      .filter((r) => !isRecordRevoked(r) && pendingTurnCount(r.conversationId) === 0)
      .sort((a, b) => (a.updatedAt || 0) - (b.updatedAt || 0))[0];
    if (!oldestIdle) return { ok: false, status: 429, error: "peer_session_capacity_full" };
    oldestIdle.revoked = true;
    oldestIdle.state = "revoked";
    oldestIdle.revokedReason = "capacity_evicted";
    oldestIdle.updatedAt = now;
    evicted = oldestIdle;
  }
  const conversationId = `pc_${crypto.randomBytes(12).toString("hex")}`;
  const rec = {
    conversationId,
    state: "creating",
    principalId: String(principalId || ""),
    credentialEpoch: Number(credentialEpoch) || 1,
    authDomainId: String(authDomainId || "legacy_v1"),
    actualSessionId: null,
    engine: String(engine || "agy"),
    mode: mode === "review" ? "review" : "chat",
    projectId: projectId ? String(projectId) : null,
    projectRoot: String(projectRoot || ""),
    projectDev: Number.isFinite(Number(projectDev)) ? Number(projectDev) : null,
    projectIno: Number.isFinite(Number(projectIno)) ? Number(projectIno) : null,
    turns: 0,
    totalDurationMs: 0,
    generation: 1,
    revoked: false,
    revokedReason: "",
    createdAt: now,
    updatedAt: now,
  };
  store.conversations[conversationId] = rec;
  if (!persistStore(store)) return { ok: false, status: 500, error: "peer_session_write_failed" };
  if (evicted) {
    REVOKED_CONVS.add(evicted.conversationId);
    if (evicted.actualSessionId) REVOKED_ACTUAL_SIDS.add(evicted.actualSessionId);
  }
  return { ok: true, rec: { ...rec } };
}

/**
 * 强归属复核：不存在、跨主体、旧凭据代次/授权域、已撤销、引擎/模式/项目目录及文件系统身份不匹配均统一返回 404；
 * 首轮尚未绑定真实会话（state=creating）时拒绝并发续聊，返回 409。
 */
export function getPeerConversation(conversationId, {
  principalId, credentialEpoch, authDomainId = null, engine, mode,
  projectId = null, projectRoot = null, projectDev = null, projectIno = null,
  allowCreating = false, checkBudget = true,
} = {}) {
  const cid = String(conversationId || "");
  if (!CONV_ID_RE.test(cid) || REVOKED_CONVS.has(cid)) return { ok: false, status: 404, error: "conversation_not_found" };
  const store = loadStore();
  const rec = store.conversations[cid];
  if (isRecordRevoked(rec)) return { ok: false, status: 404, error: "conversation_not_found" };
  if (rec.principalId !== String(principalId || "")) return { ok: false, status: 404, error: "conversation_not_found" };
  if (Number(rec.credentialEpoch) !== Number(credentialEpoch)) return { ok: false, status: 404, error: "conversation_not_found" };
  if (authDomainId != null && (rec.authDomainId || "legacy_v1") !== String(authDomainId)) {
    return { ok: false, status: 404, error: "conversation_not_found" };
  }
  if (rec.engine !== String(engine || "")) return { ok: false, status: 404, error: "conversation_not_found" };
  if (rec.mode !== (mode === "review" ? "review" : "chat")) return { ok: false, status: 404, error: "conversation_not_found" };
  if ((rec.projectId || null) !== (projectId ? String(projectId) : null)) return { ok: false, status: 404, error: "conversation_not_found" };
  if (rec.mode === "review") {
    if (projectRoot != null && rec.projectRoot !== String(projectRoot)) {
      return { ok: false, status: 404, error: "conversation_not_found" };
    }
    if (rec.projectDev != null && projectDev != null && Number(rec.projectDev) !== Number(projectDev)) {
      return { ok: false, status: 404, error: "conversation_not_found" };
    }
    if (rec.projectIno != null && projectIno != null && Number(rec.projectIno) !== Number(projectIno)) {
      return { ok: false, status: 404, error: "conversation_not_found" };
    }
  }
  const st = rec.state || (rec.actualSessionId ? "bound" : "creating");
  if (!allowCreating && (st !== "bound" || !rec.actualSessionId)) {
    return { ok: false, status: 409, error: "conversation_initializing" };
  }
  if (checkBudget) {
    if (effectiveTurns(rec) + pendingTurnCount(cid) >= PEER_LIMITS.maxTurnsPerSession) {
      return { ok: false, status: 429, error: "conversation_turn_limit" };
    }
    if (effectiveDuration(rec) >= PEER_LIMITS.maxSessionBudgetMs) {
      return { ok: false, status: 429, error: "conversation_budget_exceeded" };
    }
  }
  return { ok: true, rec: { ...rec } };
}

/** 原子预占会话轮次预算，防止并发续聊绕过单会话轮次/时长上限。 */
export function reservePeerConversationTurn(conversationId, taskId) {
  const cid = String(conversationId || ""), tid = String(taskId || "").trim();
  if (!CONV_ID_RE.test(cid) || !tid || REVOKED_CONVS.has(cid)) {
    return { ok: false, status: 404, error: "conversation_not_found" };
  }
  const rec = loadStore().conversations[cid];
  if (isRecordRevoked(rec)) return { ok: false, status: 404, error: "conversation_not_found" };
  const s = PENDING_TURNS.get(cid);
  if (s && s.has(tid)) return { ok: true };
  if (effectiveTurns(rec) + pendingTurnCount(cid, tid) >= PEER_LIMITS.maxTurnsPerSession) {
    return { ok: false, status: 429, error: "conversation_turn_limit" };
  }
  if (effectiveDuration(rec) >= PEER_LIMITS.maxSessionBudgetMs) {
    return { ok: false, status: 429, error: "conversation_budget_exceeded" };
  }
  const set = s || new Set();
  set.add(tid);
  PENDING_TURNS.set(cid, set);
  return { ok: true };
}

/** 释放预占的轮次槽位；首轮尚未绑定真实会话就失败/取消时，立即撤销 creating 句柄回收会话配额。 */
export function releasePeerConversationTurn(conversationId, taskId, { revokeIfCreating = false, reason = "creating_aborted" } = {}) {
  const cid = String(conversationId || ""), tid = String(taskId || "").trim();
  if (!CONV_ID_RE.test(cid)) return false;
  const s = PENDING_TURNS.get(cid);
  if (s && tid) {
    s.delete(tid);
    if (!s.size) PENDING_TURNS.delete(cid);
  }
  if (revokeIfCreating) {
    const rec = loadStore().conversations[cid];
    if (rec && !isRecordRevoked(rec) && (!rec.actualSessionId || rec.state === "creating")) {
      revokePeerConversation(cid, reason);
    }
  }
  return true;
}

/** 队列出队与启动引擎前的强复核：实时核验归属、预算、review 项目目录身份（realpath+dev+ino）与 chat 空目录。 */
export function validatePeerConversationForRun(peerMeta, {
  currentProject = null, fallbackProject = null, expectedCwd = "", checkBudget = true, checkEmptyChatDir = false,
} = {}) {
  if (!peerMeta || !peerMeta.conversationId) return { ok: false, reason: "peer_missing_conversation" };
  const cid = String(peerMeta.conversationId);
  if (!CONV_ID_RE.test(cid) || REVOKED_CONVS.has(cid)) return { ok: false, reason: "peer_conversation_revoked" };
  const store = loadStore();
  const rec = store.conversations[cid];
  if (isRecordRevoked(rec)) return { ok: false, reason: "peer_conversation_revoked" };
  if (rec.principalId !== String(peerMeta.principalId || "")) return { ok: false, reason: "peer_principal_mismatch" };
  if (Number(rec.credentialEpoch) !== Number(peerMeta.credentialEpoch)) return { ok: false, reason: "peer_epoch_mismatch" };
  if (peerMeta.authDomainId != null && (rec.authDomainId || "legacy_v1") !== String(peerMeta.authDomainId)) {
    return { ok: false, reason: "peer_domain_mismatch" };
  }
  if (peerMeta.expectedActualSessionId && rec.actualSessionId !== peerMeta.expectedActualSessionId) {
    return { ok: false, reason: "peer_session_mismatch" };
  }
  if (checkBudget) {
    const otherPending = pendingTurnCount(cid, String(peerMeta.taskId || ""));
    if (effectiveTurns(rec) + otherPending >= PEER_LIMITS.maxTurnsPerSession) {
      return { ok: false, reason: "conversation_turn_limit" };
    }
    if (effectiveDuration(rec) >= PEER_LIMITS.maxSessionBudgetMs) {
      return { ok: false, reason: "conversation_budget_exceeded" };
    }
  }
  if (rec.mode === "review") {
    let proj = currentProject;
    if (!proj && liveProjectResolver && rec.projectId) {
      const r = liveProjectResolver(rec.projectId);
      if (r && r.ok !== false) proj = { root: r.realRoot || r.root, dev: r.dev, ino: r.ino };
    } else if (!proj && !liveProjectResolver && fallbackProject) {
      proj = fallbackProject;
    }
    if (!proj || typeof proj.root !== "string" || !proj.root) return { ok: false, reason: "peer_project_changed" };
    let liveRoot = "", liveSt = null;
    try {
      liveRoot = fs.realpathSync(proj.root);
      liveSt = fs.statSync(liveRoot);
      if (!liveSt.isDirectory()) return { ok: false, reason: "peer_project_changed" };
    } catch { /* 项目根目录实时不可达 fail-closed */ return { ok: false, reason: "peer_project_changed" }; }
    if (rec.projectRoot !== liveRoot) return { ok: false, reason: "peer_project_changed" };
    if (rec.projectDev != null && Number(rec.projectDev) !== Number(liveSt.dev)) return { ok: false, reason: "peer_project_changed" };
    if (rec.projectIno != null && Number(rec.projectIno) !== Number(liveSt.ino)) return { ok: false, reason: "peer_project_changed" };
    if (proj.dev != null && Number(proj.dev) !== Number(liveSt.dev)) return { ok: false, reason: "peer_project_changed" };
    if (proj.ino != null && Number(proj.ino) !== Number(liveSt.ino)) return { ok: false, reason: "peer_project_changed" };
    if (expectedCwd) {
      try {
        const cwdReal = fs.realpathSync(expectedCwd);
        const cwdSt = fs.statSync(cwdReal);
        if (cwdReal !== rec.projectRoot) return { ok: false, reason: "peer_project_changed" };
        if (rec.projectDev != null && Number(rec.projectDev) !== Number(cwdSt.dev)) return { ok: false, reason: "peer_project_changed" };
        if (rec.projectIno != null && Number(rec.projectIno) !== Number(cwdSt.ino)) return { ok: false, reason: "peer_project_changed" };
      } catch { /* 预期运行目录实时不可达 fail-closed */ return { ok: false, reason: "peer_project_changed" }; }
    }
  } else if (rec.mode === "chat" && (checkEmptyChatDir || expectedCwd)) {
    const ec = verifyPeerEmptyChatDir(expectedCwd || "");
    if (!ec.ok) return { ok: false, reason: ec.reason };
  }
  return { ok: true, rec: { ...rec } };
}

/** 仅允许在首次建会话时绑定引擎返回的真实会话号；若引擎意外切换会话号则立即撤销。 */
export function bindPeerConversationSession(conversationId, actualSessionId) {
  const cid = String(conversationId || "");
  const sid = String(actualSessionId || "").trim();
  if (!CONV_ID_RE.test(cid) || !sid || REVOKED_CONVS.has(cid) || REVOKED_ACTUAL_SIDS.has(sid)) return false;
  const store = structuredClone(loadStore());
  const rec = store.conversations[cid];
  if (isRecordRevoked(rec)) return false;
  // 禁止认领已被另一个 Peer 句柄占用的会话号
  for (const [otherId, other] of Object.entries(store.conversations)) {
    if (otherId !== cid && other.actualSessionId === sid && !isRecordRevoked(other)) return false;
  }
  const now = Date.now();
  if (!rec.actualSessionId) {
    rec.actualSessionId = sid;
    rec.state = "bound";
    rec.updatedAt = now;
    return persistStore(store);
  }
  if (rec.actualSessionId === sid) {
    if (rec.state !== "bound") {
      rec.state = "bound";
      rec.updatedAt = now;
      persistStore(store);
    }
    return true;
  }
  // 引擎恢复失败后换了新的真实会话 ID：绝不静默继承旧授权，即使落盘失败也立即内存撤销
  markRevoked(rec, "session_switched", now);
  persistStore(store, { commitCacheOnFail: true });
  return false;
}

export function recordPeerConversationTurn(conversationId, { durationMs = 0, taskId = "" } = {}) {
  const cid = String(conversationId || "");
  if (!CONV_ID_RE.test(cid)) return false;
  if (taskId) releasePeerConversationTurn(cid, taskId);
  const store = structuredClone(loadStore());
  const rec = store.conversations[cid];
  if (!rec) return false;
  const nextTurns = effectiveTurns(rec) + 1;
  const nextDur = effectiveDuration(rec) + Math.max(0, Number(durationMs) || 0);
  rec.turns = nextTurns;
  rec.totalDurationMs = nextDur;
  rec.updatedAt = Date.now();
  // 即使落盘失败也立刻更新内存预算下界，防止同进程内继续放行超额轮次（fail-closed）
  TURN_FLOOR.set(cid, nextTurns);
  DURATION_FLOOR.set(cid, nextDur);
  return persistStore(store, { commitCacheOnFail: true });
}

export function revokePeerConversation(conversationId, reason = "revoked") {
  const cid = String(conversationId || "");
  if (!CONV_ID_RE.test(cid)) return false;
  REVOKED_CONVS.add(cid);
  const store = structuredClone(loadStore());
  const rec = store.conversations[cid];
  if (!rec || rec.revoked) return false;
  markRevoked(rec, reason);
  return persistStore(store, { commitCacheOnFail: true });
}

/** 用户本地接管、删除、移动或导入会话时调用，立即撤销所有指向该真实会话号的联动句柄（落盘失败亦内存生效）。 */
export function revokePeerConversationBySessionId(actualSessionId, reason = "local_takeover") {
  const sid = String(actualSessionId || "").trim();
  if (!sid) return 0;
  REVOKED_ACTUAL_SIDS.add(sid);
  const store = structuredClone(loadStore());
  const now = Date.now();
  let changed = 0;
  for (const rec of Object.values(store.conversations)) {
    if (!rec.revoked && rec.actualSessionId === sid) {
      markRevoked(rec, reason, now);
      changed += 1;
    }
  }
  if (changed > 0) persistStore(store, { commitCacheOnFail: true });
  return changed;
}

export function revokePeerConversationsBelowEpoch(epoch, reason = "epoch_rotated") {
  const minEpoch = Number(epoch) || 1;
  const store = structuredClone(loadStore());
  const now = Date.now();
  let changed = 0;
  for (const rec of Object.values(store.conversations)) {
    if (!rec.revoked && Number(rec.credentialEpoch) < minEpoch) {
      markRevoked(rec, reason, now);
      changed += 1;
    }
  }
  if (changed > 0) persistStore(store, { commitCacheOnFail: true });
  return changed;
}

export function revokeAllPeerConversations(reason = "config_reset") {
  const store = structuredClone(loadStore());
  const now = Date.now();
  let changed = 0;
  for (const rec of Object.values(store.conversations)) {
    if (!rec.revoked) {
      markRevoked(rec, reason, now);
      changed += 1;
    }
  }
  if (changed > 0) persistStore(store, { commitCacheOnFail: true });
  return changed;
}

export function isPeerOwnedSession(actualSessionId) {
  const sid = String(actualSessionId || "").trim();
  if (!sid || REVOKED_ACTUAL_SIDS.has(sid)) return false;
  const store = loadStore();
  return Object.values(store.conversations).some((r) => !isRecordRevoked(r) && r.actualSessionId === sid);
}

export function _resetPeerSessionsForTest({ clearResolver = false } = {}) {
  cache = null;
  loadedPath = "";
  REVOKED_CONVS.clear();
  REVOKED_ACTUAL_SIDS.clear();
  PENDING_TURNS.clear();
  TURN_FLOOR.clear();
  DURATION_FLOOR.clear();
  if (clearResolver) liveProjectResolver = null;
}
