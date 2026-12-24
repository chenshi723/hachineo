// ─────────────────────────────────────────────────────────────────────
//  session-rollout.mjs —— Codex 会话 Rollout 文件与线程生命周期协同（L1）
//
//  严格遵循规则 #5（Engine Isolation Wall）：严禁导入 codex-*.mjs，
//  仅通过 engine-port.mjs（poolPort / getEngineName）与 engine-catalog.mjs 协同：
//    · 删消息 / 回退回合时 best-effort 调用 poolPort().revertThread
//    · 回收站彻底删除时调用 poolPort().archiveThread 并清理 ~/.codex/sessions 匹配 rollout
//    · 导出 Codex 会话时附带匹配 rollout JSONL 内容与元数据
//    · 会话列表按需通过 poolPort().listThreads 与活线程对账（不影响 AGY 列表与性能）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import { CFG, SID_RE, log } from "./config.mjs";
import { getEngineName, isEnginePortsBound, poolPort } from "./engine-port.mjs";
import { isCodexRuntime } from "./engine-catalog.mjs";

const MAX_SCAN_DEPTH = 5;
const MAX_SCAN_FILES = 4000;
const MAX_META_PEEKS = 200;
const META_PEEK_BYTES = 4096;
const LIST_THREADS_TIMEOUT_MS = 1500;

export function isCodexSessionRuntime() {
  return isCodexRuntime(CFG.engine || (isEnginePortsBound() ? getEngineName() : null));
}

export function resolveCodexHomeDir() {
  const envHome = String(process.env.CODEX_HOME || "").trim();
  return envHome ? path.resolve(envHome) : path.join(CFG.home, ".codex");
}

function filenameMatchesSession(name, sessionId) {
  if (!name) return false;
  const stem = name.endsWith(".jsonl.zst") ? name.slice(0, -10) : (name.endsWith(".jsonl") ? name.slice(0, -6) : "");
  if (!stem) return false;
  return stem === sessionId || stem.endsWith("-" + sessionId) || stem.endsWith("_" + sessionId);
}

/** O_NOFOLLOW 读取 rollout（含 .jsonl.zst）首行元数据并核对线程/会话 ID（防软链读取） */
function rolloutHeaderMatchesSession(absFile, sessionId) {
  let fd = -1;
  try {
    const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0) | (fs.constants.O_NONBLOCK || 0);
    fd = fs.openSync(absFile, flags);
    const st = fs.fstatSync(fd);
    if (!st.isFile() || st.size <= 0) return false;
    let text = "";
    if (absFile.endsWith(".jsonl.zst")) {
      if (typeof zlib.zstdDecompressSync !== "function" || st.size > 32 * 1024 * 1024) return false;
      const raw = Buffer.alloc(st.size);
      let off = 0;
      while (off < st.size) {
        const n = fs.readSync(fd, raw, off, st.size - off, off);
        if (n <= 0) break;
        off += n;
      }
      const out = zlib.zstdDecompressSync(raw.subarray(0, off), { maxOutputLength: 16 * 1024 * 1024 });
      text = out.subarray(0, Math.min(out.length, META_PEEK_BYTES)).toString("utf8");
    } else {
      const buf = Buffer.alloc(Math.min(st.size, META_PEEK_BYTES));
      const n = fs.readSync(fd, buf, 0, buf.length, 0);
      if (n <= 0) return false;
      text = buf.subarray(0, n).toString("utf8");
    }
    const nl = text.indexOf("\n");
    const first = (nl >= 0 ? text.slice(0, nl) : text).trim();
    if (!first) return false;
    const rec = JSON.parse(first);
    if (!rec || typeof rec !== "object") return false;
    const cands = [rec.id, rec.sessionId, rec.threadId, rec.thread_id, rec.payload?.id, rec.payload?.thread_id, rec.payload?.session_id];
    return cands.some((v) => typeof v === "string" && v === sessionId);
  } catch { /* 无法读取或非 JSON 首行视为不匹配 */ return false; }
  finally {
    if (fd >= 0) { try { fs.closeSync(fd); } catch { /* 关闭句柄失败忽略 */ } }
  }
}

/** 扫描 $CODEX_HOME/{sessions,archived_sessions} 中匹配 sessionId 的 rollout JSONL 文件（不跟软链） */
export function findCodexRolloutFiles(sessionId, { codexHome = resolveCodexHomeDir() } = {}) {
  const sid = String(sessionId || "").trim();
  if (!sid || !SID_RE.test(sid) || sid.includes("/") || sid.includes("\\")) return [];
  const root = path.resolve(codexHome);
  const found = [];
  let scanned = 0;
  let peeked = 0;

  const walk = (absDir, relDir, archive, depth) => {
    if (depth > MAX_SCAN_DEPTH || scanned >= MAX_SCAN_FILES) return;
    let ents;
    try { ents = fs.readdirSync(absDir, { withFileTypes: true }).sort((a, b) => (a.name < b.name ? -1 : 1)); }
    catch { /* 目录不存在或不可读时跳过 */ return; }
    for (const ent of ents) {
      if (scanned >= MAX_SCAN_FILES) return;
      if (ent.isSymbolicLink()) continue;
      const abs = path.join(absDir, ent.name);
      const rel = relDir ? `${relDir}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        walk(abs, rel, archive, depth + 1);
        continue;
      }
      if (!ent.isFile() || (!ent.name.endsWith(".jsonl") && !ent.name.endsWith(".jsonl.zst"))) continue;
      scanned++;
      let matched = filenameMatchesSession(ent.name, sid);
      if (!matched && ent.name.startsWith("rollout-") && peeked < MAX_META_PEEKS) {
        peeked++;
        matched = rolloutHeaderMatchesSession(abs, sid);
      }
      if (!matched) continue;
      try {
        const lst = fs.lstatSync(abs);
        if (lst.isSymbolicLink() || !lst.isFile()) continue;
        found.push({ file: abs, rel, archive, size: lst.size, mtimeMs: Math.floor(lst.mtimeMs) });
      } catch { /* 读取文件属性失败跳过 */ }
    }
  };

  for (const [sub, archive] of [["sessions", false], ["archived_sessions", true]]) {
    const subDir = path.join(root, sub);
    let st;
    try { st = fs.lstatSync(subDir); } catch { /* 子目录不存在跳过 */ continue; }
    if (st.isSymbolicLink() || !st.isDirectory()) continue;
    walk(subDir, sub, archive, 0);
  }
  return found;
}

/** 回退前同步备份匹配的 Codex rollout 文件，供 10 秒内 undoDelete 完整回滚磁盘状态 */
export function backupCodexRollouts(sessionId, destDir, { codexHome = resolveCodexHomeDir() } = {}) {
  const sid = String(sessionId || "").trim();
  if (!sid || !SID_RE.test(sid) || !destDir) return [];
  const matches = findCodexRolloutFiles(sid, { codexHome });
  if (!matches.length) return [];
  fs.mkdirSync(destDir, { recursive: true, mode: 0o700 });
  const backups = [];
  for (let i = 0; i < matches.length; i++) {
    const m = matches[i];
    try {
      const lst = fs.lstatSync(m.file);
      if (lst.isSymbolicLink() || !lst.isFile()) continue;
      const backupFile = path.join(destDir, `r${i}.jsonl`);
      fs.copyFileSync(m.file, backupFile);
      try { fs.chmodSync(backupFile, 0o600); } catch { /* 权限收窄失败不阻断备份 */ }
      backups.push({ origFile: m.file, backupFile });
    } catch (e) {
      log(`[codex-rollout] 备份 rollout 失败 (${m.file}): ${e?.message || e}`);
    }
  }
  return backups;
}

/** 撤销删消息 / 撤回时原子还原先前备份的 Codex rollout 文件 */
export function restoreCodexRollouts(backups) {
  if (!Array.isArray(backups) || !backups.length) return 0;
  let restored = 0;
  for (const item of backups) {
    if (!item?.origFile || !item?.backupFile || !fs.existsSync(item.backupFile)) continue;
    try {
      const dstDir = path.dirname(item.origFile);
      fs.mkdirSync(dstDir, { recursive: true });
      try {
        const st = fs.lstatSync(item.origFile);
        if (st.isSymbolicLink()) continue;
      } catch { /* 原文件已删除时允许直接恢复 */ }
      const tmp = `${item.origFile}.undo-${process.pid}-${Date.now()}-${restored}`;
      try {
        fs.copyFileSync(item.backupFile, tmp, fs.constants.COPYFILE_EXCL);
        const fd = fs.openSync(tmp, "r+");
        try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
        fs.renameSync(tmp, item.origFile);
        restored++;
      } catch (e) {
        try { fs.rmSync(tmp, { force: true }); } catch { /* 清理临时恢复文件失败可忽略 */ }
        throw e;
      }
    } catch (e) {
      log(`[codex-rollout] 恢复 rollout 失败 (${item.origFile}): ${e?.message || e}`);
    }
  }
  return restored;
}

/** 清理已淘汰的 edit 备份关联的 rollout 备份子目录 */
export function removeCodexRolloutBackup(editsDir, backupName) {
  if (!editsDir || !backupName) return;
  try { fs.rmSync(path.join(editsDir, ".rollouts", backupName), { recursive: true, force: true }); }
  catch { /* 清理过期 rollout 备份目录失败可忽略 */ }
}

/** 同步删消息场景的一体化 Codex 回退跟踪：更新 undoEntry.revertPending 并判断撤销是否安全 */
export function trackCodexDeleteRevert({ undoEntry, sessionId, cwd, numTurns, rolloutBackups }) {
  let settled = false;
  const dispatched = revertCodexThreadBestEffort({
    sessionId, cwd, numTurns,
    onSettled: () => { settled = true; undoEntry.revertPending = false; },
  });
  if (dispatched && !settled) undoEntry.revertPending = true;
  return !dispatched || (Array.isArray(rolloutBackups) && rolloutBackups.length > 0);
}

const IN_FLIGHT_REVERTS = new Map();

/** 返回指定会话是否仍有未结算的在途 revert RPC（Promise.race 超时后后台请求未结束前始终为 true） */
export function hasInFlightRevert(sessionId) {
  const sid = String(sessionId || "").trim();
  const set = sid ? IN_FLIGHT_REVERTS.get(sid) : null;
  return Boolean(set && set.size > 0);
}

/** 同步等待 Codex 线程回滚完成（带超时边界），供 rewindTurn 等异步事务保证前后端一致 */
export async function revertCodexThreadNow({ sessionId, cwd = "", numTurns = 1, beforeTurnId = "", expectedTailTurnId = "", expectedSuffixIds = null, timeoutMs = 8000 } = {}) {
  if (!isCodexSessionRuntime() || !isEnginePortsBound()) {
    return { attempted: false, ok: false, reverted: false, ambiguous: false };
  }
  const sid = String(sessionId || "").trim();
  if (!sid) return { attempted: false, ok: false, reverted: false, ambiguous: false };
  const fn = poolPort().revertThread;
  if (typeof fn !== "function") return { attempted: false, ok: false, reverted: false, ambiguous: false };
  const turns = Math.max(1, Math.floor(Number(numTurns) || 1));
  const targetBefore = String(beforeTurnId || "").trim();
  const tailId = String(expectedTailTurnId || "").trim();
  let timer = null;
  const req = Promise.resolve().then(() => fn({
    sessionId: sid,
    cwd: cwd || CFG.workspace,
    numTurns: turns,
    ...(targetBefore ? { beforeTurnId: targetBefore } : {}),
    ...(tailId ? { expectedTailTurnId: tailId } : {}),
    ...(Array.isArray(expectedSuffixIds) ? { expectedSuffixIds } : {}),
  }));
  let set = IN_FLIGHT_REVERTS.get(sid);
  if (!set) { set = new Set(); IN_FLIGHT_REVERTS.set(sid, set); }
  set.add(req);
  req.finally(() => {
    set.delete(req);
    if (set.size === 0 && IN_FLIGHT_REVERTS.get(sid) === set) IN_FLIGHT_REVERTS.delete(sid);
  }).catch(() => { /* 已由主等待或超时路径处理 */ });
  try {
    const wait = new Promise((_, reject) => {
      timer = setTimeout(() => reject(Object.assign(new Error("revertThread timeout"), { ambiguous: true, timedOut: true })), Math.max(500, Number(timeoutMs) || 8000));
      timer.unref?.();
    });
    const res = await Promise.race([req, wait]);
    return {
      attempted: true,
      ok: Boolean(res?.ok),
      reverted: Boolean(res?.reverted),
      ambiguous: Boolean(res?.ambiguous),
      beforeTurnId: String(res?.beforeTurnId || targetBefore || ""),
      error: res?.error ? String(res.error) : "",
    };
  } catch (e) {
    if (e?.timedOut) {
      try { poolPort().closeSession?.(sid); } catch { /* 排空旧分片失败仍由 IN_FLIGHT_REVERTS 锁兜底 */ }
    }
    log(`[codex-rollout] revertThread 等待失败 (${sid.slice(0, 8)}): ${e?.message || e}`);
    return {
      attempted: true,
      ok: false,
      reverted: false,
      ambiguous: true,
      beforeTurnId: targetBefore,
      error: String(e?.message || e),
    };
  } finally {
    if (timer) clearTimeout(timer);
  }
}

/** 查询 Codex 线程当前真实轮次列表（倒序），供未决历史事务跨重启对账使用 */
export async function listCodexThreadTurnsDescNow({ sessionId, cwd = "", timeoutMs = 8000 } = {}) {
  if (!isCodexSessionRuntime() || !isEnginePortsBound()) {
    return { ok: false, turns: [], incomplete: false, error: "codex_runtime_unavailable" };
  }
  const sid = String(sessionId || "").trim();
  if (!sid) return { ok: false, turns: [], incomplete: false, error: "missing_session_id" };
  const fn = poolPort().listThreadTurnsDesc;
  if (typeof fn !== "function") return { ok: false, turns: [], incomplete: false, error: "missing_list_turns_port" };
  let timer = null;
  try {
    const req = Promise.resolve().then(() => fn({ sessionId: sid, cwd: cwd || CFG.workspace }));
    const wait = new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error("listThreadTurnsDesc timeout")), Math.max(500, Number(timeoutMs) || 8000));
      timer.unref?.();
    });
    const res = await Promise.race([req, wait]);
    return {
      ok: Boolean(res?.ok),
      turns: Array.isArray(res?.turns) ? res.turns : [],
      incomplete: Boolean(res?.incomplete),
      error: res?.error ? String(res.error) : "",
    };
  } catch (e) {
    return { ok: false, turns: [], incomplete: false, error: String(e?.message || e) };
  } finally {
    if (timer) clearTimeout(timer);
  }
}

/** 删除/回退 Codex 会话回合时 best-effort 通知引擎池回滚线程 */
export function revertCodexThreadBestEffort({ sessionId, cwd = "", numTurns = 1, onSettled = null } = {}) {
  if (!isCodexSessionRuntime() || !isEnginePortsBound()) return false;
  const sid = String(sessionId || "").trim();
  if (!sid) return false;
  const fn = poolPort().revertThread;
  if (typeof fn !== "function") return false;
  const turns = Math.max(1, Math.floor(Number(numTurns) || 1));
  try {
    const ret = fn({ sessionId: sid, cwd: cwd || CFG.workspace, numTurns: turns });
    if (ret && typeof ret.then === "function") {
      ret
        .catch((e) => log(`[codex-rollout] revertThread 失败 (${sid.slice(0, 8)}): ${e?.message || e}`))
        .finally(() => { try { onSettled?.(); } catch { /* 回调异常忽略 */ } });
    } else {
      try { onSettled?.(); } catch { /* 回调异常忽略 */ }
    }
    return true;
  } catch (e) {
    log(`[codex-rollout] revertThread 异常 (${sid.slice(0, 8)}): ${e?.message || e}`);
    try { onSettled?.(); } catch { /* 回调异常忽略 */ }
    return false;
  }
}

/** 永久彻底删除会话时仅经引擎归档 Codex 线程（严禁网关绕开上游引用检查直接裸删磁盘 rollout 文件） */
export async function archiveAndPurgeCodexRollouts({ sessionId, cwd = "" } = {}) {
  const sid = String(sessionId || "").trim();
  if (!sid || !SID_RE.test(sid)) return { archived: false, attempted: false, notFound: false, error: "", removed: [], bareDeleteDisabled: true };
  let archived = false;
  let attempted = false;
  let notFound = false;
  let error = "";
  if (isEnginePortsBound()) {
    const fn = poolPort().archiveThread;
    if (typeof fn === "function") {
      attempted = true;
      try {
        const res = await fn({ sessionId: sid, cwd: cwd || CFG.workspace });
        if (!(res && typeof res === "object" && (res.ok === false || res.archived === false))) {
          archived = true;
        } else {
          error = String(res.error || "archive_failed");
          notFound = /no rollout|not found|already archived/i.test(error);
        }
      } catch (e) {
        error = String(e?.message || e);
        notFound = /no rollout|not found|already archived/i.test(error);
        log(`[codex-rollout] archiveThread 失败 (${sid.slice(0, 8)}): ${error}`);
      }
    }
  }
  return { archived, attempted, notFound, error, removed: [], bareDeleteDisabled: true };
}

/** 永久彻底删除前校验 Codex 归档结果：有真实 rollout 或归档 RPC 真实失败时返回可重试错误，阻止删除本地回收站槽位 */
export async function ensureCodexArchivedBeforePurge({ sessionId, cwd = "" } = {}) {
  const arch = await archiveAndPurgeCodexRollouts({ sessionId, cwd });
  if (arch.archived || arch.notFound) return { ok: true, ...arch };
  const hasRollout = findCodexRolloutFiles(sessionId).length > 0;
  const infraMissing = !hasRollout && (!arch.attempted || /codex provider context unavailable|codex binary|ENOENT/i.test(arch.error || ""));
  return infraMissing ? { ok: true, ...arch } : { ok: false, ...arch };
}

/** 导出会话时收集匹配的 Codex rollout 文件条目与清单元数据 */
export function collectCodexExportRollouts(sessionId, { codexHome = resolveCodexHomeDir() } = {}) {
  const sid = String(sessionId || "").trim();
  if (!sid) return { entries: [], rollouts: [] };
  if (!isCodexSessionRuntime() && !fs.existsSync(path.join(path.resolve(codexHome), "sessions"))) {
    return { entries: [], rollouts: [] };
  }
  const matches = findCodexRolloutFiles(sid, { codexHome });
  const entries = [];
  const rollouts = [];
  for (const m of matches) {
    const zipPath = `sessions/${sid}/rollouts/${m.rel}`;
    entries.push({ name: zipPath, file: m.file });
    rollouts.push({ path: zipPath, name: path.basename(m.file), archive: m.archive, size: m.size, mtimeMs: m.mtimeMs });
  }
  return { entries, rollouts };
}

function normalizeTimestampMs(raw, fallback = 0) {
  const n = Number(raw);
  if (Number.isFinite(n) && n > 0) return n < 1e12 ? Math.floor(n * 1000) : Math.floor(n);
  if (typeof raw === "string" && raw.trim()) {
    const parsed = Date.parse(raw);
    if (Number.isFinite(parsed) && parsed > 0) return Math.floor(parsed);
  }
  return fallback;
}

function extractThreadList(raw) {
  if (Array.isArray(raw)) return raw;
  if (raw && typeof raw === "object") {
    if (Array.isArray(raw.threads)) return raw.threads;
    if (Array.isArray(raw.data)) return raw.data;
    if (Array.isArray(raw.items)) return raw.items;
  }
  return [];
}

/** 与 Codex app-server 活跃线程列表对账（AGY 模式零开销直通；超时或失败安全回退本地列表） */
export async function reconcileCodexThreads(list, {
  cwd = "",
  limit = 150,
  names = {},
  pins = {},
  misc = {},
  isTrashed = null,
  timeoutMs = LIST_THREADS_TIMEOUT_MS,
} = {}) {
  const baseTotal = list?.total ?? list.length;
  if (!isCodexSessionRuntime() || !isEnginePortsBound()) {
    return { sessions: list, total: baseTotal };
  }
  const fn = poolPort().listThreads;
  if (typeof fn !== "function") {
    return { sessions: list, total: baseTotal };
  }
  let raw;
  let timer = null;
  try {
    const req = Promise.resolve().then(() => fn(cwd ? { cwd } : {}));
    const wait = new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error("listThreads timeout")), Math.max(50, Number(timeoutMs) || LIST_THREADS_TIMEOUT_MS));
      timer.unref?.();
    });
    raw = await Promise.race([req, wait]);
  } catch (e) {
    log(`[codex-rollout] listThreads 对账回退本地列表: ${e?.message || e}`);
    return { sessions: list, total: baseTotal };
  } finally {
    if (timer) clearTimeout(timer);
  }
  const threads = extractThreadList(raw);
  if (!threads.length) return { sessions: list, total: baseTotal };

  const liveMap = new Map();
  for (const t of threads) {
    if (!t || typeof t !== "object") continue;
    const id = String(t.id || t.threadId || t.sessionId || "").trim();
    if (!id || !SID_RE.test(id)) continue;
    if (t.archived === true || String(t.status || t.state || "").toLowerCase() === "archived") continue;
    liveMap.set(id, {
      id,
      title: String(t.title || t.preview || t.name || "").trim(),
      cwd: String(t.cwd || t.workingDirectory || CFG.workspace),
      mtime: normalizeTimestampMs(t.updatedAt ?? t.updated_at ?? t.mtime ?? t.createdAt ?? t.created_at, Date.now()),
      created: normalizeTimestampMs(t.createdAt ?? t.created_at ?? t.updatedAt ?? t.updated_at, 0),
      state: String(t.status || t.state || "active"),
    });
  }
  if (!liveMap.size) return { sessions: list, total: baseTotal };

  const seen = new Set();
  const merged = list.map((item) => {
    seen.add(item.id);
    const live = liveMap.get(item.id);
    if (!live) return item;
    return { ...item, threadLive: true, threadState: live.state };
  });

  let added = 0;
  for (const [id, live] of liveMap) {
    if (seen.has(id)) continue;
    if (typeof isTrashed === "function" && isTrashed(id)) continue;
    merged.push({
      id,
      title: names[id] || live.title || id.slice(0, 8),
      renamed: Boolean(names[id]),
      cwd: live.cwd,
      mtime: live.mtime,
      created: live.created,
      pinned: pins[id] || 0,
      misc: Boolean(misc[id]),
      sizeKb: 0,
      external: true,
      threadLive: true,
      threadState: live.state,
    });
    added++;
  }
  if (!added) return { sessions: merged, total: baseTotal };

  merged.sort((a, b) => {
    const ap = a.pinned ? 1 : 0, bp = b.pinned ? 1 : 0;
    if (ap !== bp) return bp - ap;
    if (ap && a.pinned !== b.pinned) return b.pinned - a.pinned;
    return (b.mtime || 0) - (a.mtime || 0);
  });
  const cap = Math.max(list.length, Number(limit) || 150);
  return { sessions: merged.slice(0, cap), total: baseTotal + added };
}
