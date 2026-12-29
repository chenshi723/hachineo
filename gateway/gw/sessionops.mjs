import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, SID_RE, log, tz } from "./config.mjs";
export { SID_RE } from "./config.mjs";
import { NAMES, PINS, absorbImportedTitle, bindPurgeCleanupPort, clearSessionMeta, findSessionFile, forgetMisc, invalidatePeekCache, isPurgeCleanupPortBound, peekSession, realWorkspace, requirePurgeCleanupPort, restoreSessionMeta, runSyncPurgeCleanup, saveNames, sessionFilePresence } from "./session-meta.mjs";
export { bindPurgeCleanupPort, isPurgeCleanupPortBound, realWorkspace };
import { LAST_SESSION, SESSION_MUTATING, TRASH_HOOKS, forgetSession, runOfSession } from "./runs.mjs";
export { SESSION_MUTATING };
import { forgetSeal, sealSession } from "./integrity.mjs";
import { zipEntries, zipExtract, zipToFile } from "./bigfile.mjs";
import { isObj, loadState, saveState, stateUnread } from "./statefile.mjs";
import { noteManaged } from "./sessmanaged.mjs";
import { getEngineName, housekeepPort, poolPort } from "./engine-port.mjs";
import { projectSlug } from "./project-dir.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { isHistoryTxLocked } from "./session-history-tx.mjs";
import { collectCodexExportRollouts, removeCodexRolloutBackup } from "./session-rollout.mjs";
import { revokePeerConversationBySessionId } from "./peer-sessions.mjs";
import { createSessionEditOps, locateUserTurn, rewriteCwd, turnUserText } from "./sessionops-edits.mjs";
import {
  EDITS_DIR, TRASH_DIR, absent, claudeTmpRoot, cleanupFiles, dirBytes,
  fileId, freeBytes, hasLiveCopy, inTrash, isDirPath, legacyMainMatches, legacyRestoreTail,
  listTrash, mainIn, metaIn, moveTrashEntry, occupied, projectParts, readDirIfPresent, readTrash,
  removeCleanupFile, removeSlot, reserveExportFile, sideIn, slotOf,
  syncDir, syncMove, trashError, trashIds, trashPresence, validProject, validTrashId,
} from "./sessionops-trash-fs.mjs";

export { EDITS_DIR, claudeTmpRoot, inTrash, listTrash, locateUserTurn, reserveExportFile, trashPresence, turnUserText };
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const sessionBusy = (id) => Boolean(SESSION_MUTATING.has(id) || runOfSession(id) || poolPort().hasIdleBurst(id) || isHistoryTxLocked(id));
export const TRASH_KEEP_DAYS = 30;

const UNDO = new Map();
const ORPHAN_FILE = path.join(CFG.home, "ccapp-session-orphans.json");
const ORPHAN_MAX_STATE_BYTES = 16 << 20;
const ORPHAN_HEADS = new Map();
const SESSION_EDIT_GEN = new Map();
export function bumpSessionEditGen(sid) {
  if (sid) SESSION_EDIT_GEN.set(sid, (SESSION_EDIT_GEN.get(sid) || 0) + 1);
}
export function pruneOrphanHeads(sid, removedUuids) {
  if (!sid || !removedUuids || !removedUuids.size) return true;
  const set = ORPHAN_HEADS.get(sid);
  if (!set || !set.size) return true;
  let changed = false;
  for (const u of removedUuids) {
    if (set.delete(u)) changed = true;
  }
  if (!changed) return true;
  if (!set.size) ORPHAN_HEADS.delete(sid);
  return saveOrphans();
}
function loadOrphans() {
  const r = loadState(ORPHAN_FILE, {
    max: ORPHAN_MAX_STATE_BYTES,
    shape: (j) => {
      if (!isObj(j)) return undefined;
      const o = {};
      for (const [k, v] of Object.entries(j)) if (Array.isArray(v)) o[k] = v.filter((x) => typeof x === "string" && x.length > 0);
      return o;
    },
    fallback: () => ({}),
  });
  if (r.bad && !r.kept) return false;
  for (const [k, v] of Object.entries(r.data)) if (v.length && !ORPHAN_HEADS.has(k)) ORPHAN_HEADS.set(k, new Set(v));
  return true;
}
loadOrphans();
function saveOrphans() {
  let trashIdsSet = null;
  try {
    fs.accessSync(PATHS.projects, fs.constants.R_OK);
    trashIdsSet = new Set(listTrash({ strict: true }).map((t) => t.id));
  } catch { /* 目录或回收站暂时不可读时不裁剪，绝不误丢活跃孤立边界 */ }
  const o = {};
  for (const [k, s] of ORPHAN_HEADS) {
    if (!s.size) continue;
    // 仅当项目目录完整可读且确认会话文件缺失（非 unreadable）且不在回收站时才裁剪（R3-M01）
    if (trashIdsSet && !trashIdsSet.has(k) && sessionFilePresence(k) === "missing") {
      ORPHAN_HEADS.delete(k);
      continue;
    }
    o[k] = [...s];
  }
  return saveState(ORPHAN_FILE, o, { pretty: false });
}

const { recordUndoEdit, deleteMessage, undoDelete } = createSessionEditOps({
  editsDir: EDITS_DIR,
  isSessionBusy: sessionBusy,
  orphanHeads: ORPHAN_HEADS,
  saveOrphans,
  undoMap: UNDO,
  onSessionMutated: bumpSessionEditGen,
});
export { recordUndoEdit, deleteMessage, undoDelete };

/** 只读查询某会话删除提问后遗留的孤立回复起点 uuid 集合（返回副本，禁止外部修改内部状态）。 */
export function getOrphanHeads(sid) {
  const s = sid ? ORPHAN_HEADS.get(sid) : null;
  return s && s.size ? new Set(s) : null;
}

/** 只读快照：同步返回某会话的编辑代次与孤立回复起点副本，供异步导出校验文件与边界是否同代。 */
export function getSessionEditSnapshot(sid) {
  return { gen: sid ? (SESSION_EDIT_GEN.get(sid) || 0) : 0, orphans: getOrphanHeads(sid) };
}

const SID_BUSY = new Map();   // 跨异步解包与彻底删除互斥；同步搬移不让出事件循环
function holdTrashId(id) {
  let resolve;
  const done = new Promise((r) => { resolve = r; });
  SID_BUSY.set(id, done);
  return () => { SID_BUSY.delete(id); resolve(); };
}
function writeTrash(slot, meta) {
  if (!saveState(metaIn(slot), meta, { pretty: false })) throw trashError("write_failed", tz("没保存上：存储满了或没有权限"));
  syncDir(slot);
}
function setTrashPhase(slot, meta, phase, extra = {}) {
  const next = { ...meta, tx: { ...meta.tx, phase, ...extra } };
  writeTrash(slot, next);
  return next;
}
function notifyTrash(id) {
  let failure;
  for (const f of TRASH_HOOKS) {
    try { f(id); } catch (e) { failure ??= e; log(`回收后续处理出错：${e.message}`); }
  }
  if (failure) throw failure;
}
function completeTrash(slot, meta) {
  const { id, project, tx } = meta;
  if (fileId(absent(mainIn(slot, id))) !== tx.file || fileId(absent(sideIn(slot))) !== tx.side)
    throw new Error(`Trash files changed: ${id}`);
  // 不能用旧的删除事件清掉同号新会话的引用，也不能当作钩子已成功而丢掉撤销依据。
  if (hasLiveCopy(id)) throw occupied();
  let ok = clearSessionMeta(id);
  if (LAST_SESSION?.id === id) ok = forgetSession() && ok;
  notifyTrash(id);
  if (!ok) throw trashError("write_failed", tz("没保存上：存储满了或没有权限"));
  syncDir(CFG.home);
  invalidatePeekCache(projectParts(project, id).file);
  return setTrashPhase(slot, meta, "ready");
}
function settleTrashMove(slot, meta) {
  const { id, project, tx } = meta;
  const { dir, file, side } = projectParts(project, id);
  const mf = mainIn(slot, id), sd = sideIn(slot);
  const inFile = fileId(absent(mf)), inSide = fileId(absent(sd));
  if (inFile === tx.file && inSide === tx.side) {
    syncMove(slot, dir);
    return setTrashPhase(slot, meta, "notify");
  }
  // 只有一段成功：先把附件归位，再放回主记录。若中途同名路径被占，拒绝覆盖并保留事务。
  if (inSide) moveTrashEntry(sd, side, tx.side);
  else if (fileId(absent(side)) !== tx.side) throw new Error(`Trash attachment changed: ${id}`);
  if (inFile) moveTrashEntry(mf, file, tx.file);
  else if (fileId(absent(file)) !== tx.file) throw new Error(`Trash transcript changed: ${id}`);
  syncMove(slot, dir);
  removeSlot(slot);
  return null;
}
export function trashSession(id) {
  if (!validTrashId(id)) return { ok: false, error: "bad id" };
  if (SID_BUSY.has(id) || sessionBusy(id)) return { ok: false, error: "busy", message: tz("这个会话正在生成中。") };
  const slot = slotOf(id);
  if (absent(slot)) {
    const pending = reconcileSlot(id, false);
    if (pending) {
      if (pending.tx?.phase === "purging") return { ok: false, error: "purge_pending" };
      if (!hasLiveCopy(id)) {
        // 回收通知上次没落盘（notify）：把没跑完的钩子补完，按已删除返回；ready 的整条都在回收站，重删直接算成功。
        // 补跑失败就把底层错误报出来，别给误导性的「同名会话已存在」（复核 P2-3）
        if (pending.tx?.phase === "notify") {
          try { completeTrash(slot, pending); } catch (e) { return { ok: false, error: "write_failed", message: e.message }; }
        }
        return { ok: true };
      }
      return { ok: false, error: "exists", message: occupied().message };
    }
  }
  const found = findSessionFile(id);
  if (!found) return { ok: false, error: "not found" };
  const { file, project } = found;
  if (!validProject(project)) throw new Error("Invalid project directory");
  // 这些状态只按会话号索引；已有另一份活记录时不能先挪文件、到通知阶段才拒绝。
  if (hasLiveCopy(id, project)) return { ok: false, error: "exists", message: occupied().message };
  // 搬移进回收站前关闭常驻 ACP 进程，防止后台 agy 继续把已删会话写回原路径导致恢复报 409 exists（C-03）
  poolPort().closeSession(id);
  const { dir, side } = projectParts(project, id);
  const st = absent(file), sideSt = absent(side);
  if (!st?.isFile() || (sideSt && !sideSt.isDirectory())) throw new Error("Invalid session files");
  const { title, cwd } = peekSession(file), sideSize = dirBytes(side);
  const meta = { id, project, title: NAMES[id] || title, renamed: !!NAMES[id], pinned: PINS[id] || 0,
    cwd, mtime: Number(st.mtimeNs) / 1e6, size: Number(st.size), sideSize, total: Number(st.size) + sideSize, deletedAt: Date.now(),
    tx: { v: 1, phase: "moving", file: fileId(st), side: fileId(sideSt) } };
  fs.mkdirSync(TRASH_DIR, { recursive: true });
  fs.mkdirSync(slot);   // 不覆盖上一代回收站条目
  try {
    writeTrash(slot, meta);
    syncDir(TRASH_DIR);
    syncDir(CFG.home);
  } catch (e) {
    // 还没搬过任何东西；保留意图亦无害，恢复时按现有落点撤销。
    try { removeSlot(slot); } catch (err) { log(`回收占位清理失败 ${id}: ${err.message}`); }
    if (e.code === "write_failed") return { ok: false, error: e.code, message: e.message };
    throw e;
  }
  try {
    moveTrashEntry(file, mainIn(slot, id), meta.tx.file);
    if (sideSt) moveTrashEntry(side, sideIn(slot), meta.tx.side);
  } catch (e) {
    try { settleTrashMove(slot, meta); } catch (err) { throw new Error(`回收失败，等待恢复 ${id}: ${e.message}; ${err.message}`, { cause: e }); }
    throw e;
  }
  syncMove(slot, dir);
  completeTrash(slot, setTrashPhase(slot, meta, "notify"));
  return { ok: true };
}

function saveRestoreMeta(meta) {
  if (!restoreSessionMeta(meta)) return false;
  syncDir(CFG.home);
  return true;
}
function finishRestore(slot, meta, file) {
  revokePeerConversationBySessionId(meta.id, "restored");
  removeSlot(slot);
  // 原 cwd 不见了则沿用以前的补救；改写会换掉 inode，要在搬移事务收口之后做。
  if (meta.cwd && !isDirPath(meta.cwd)) {
    try { rewriteCwd(file, realWorkspace(), meta.id); bumpSessionEditGen(meta.id); } catch (e) { log(`恢复会话：cwd 改写失败（${e.code || e.message}），保留原 cwd`); }
  }
}
function settleRestore(slot, meta) {
  const { id, tx } = meta;
  const { dir, file, side } = projectParts(tx.target, id);
  const mf = mainIn(slot, id), sd = sideIn(slot);
  const inFile = fileId(absent(mf)), inSide = fileId(absent(sd));
  if (!inFile && fileId(absent(file)) === tx.file) {
    if (inSide && inSide === tx.side) moveTrashEntry(sd, side, tx.side); // 老版已放回主记录，只差附件
    else if (inSide || fileId(absent(side)) !== tx.side) throw new Error(`Restore attachment changed: ${id}`);
    syncMove(slot, dir);
    finishRestore(slot, meta, file);
    return null;
  }
  if (inFile !== tx.file) throw new Error(`Restore transcript changed: ${id}`);
  if (inSide !== tx.side) moveTrashEntry(side, sd, tx.side);
  syncMove(slot, dir);
  // 会话仍在回收站。撤回刚为恢复写入的名字/置顶，不重放删除事件。
  if (!hasLiveCopy(id)) {
    if (!clearSessionMeta(id))
      throw trashError("write_failed", tz("没保存上：存储满了或没有权限"));
    syncDir(CFG.home);
  }
  return setTrashPhase(slot, meta, "ready");
}
function reconcileSlot(id, hooks = true) {
  const slot = slotOf(id);
  let m = readTrash(slot, id);
  if (!m) { if (absent(slot)) removeSlot(slot); return null; }
  if (!m.tx) {
    const main = absent(mainIn(slot, id)), side = absent(sideIn(slot));
    if (!main) {
      // 老版可能在第一段换名前退出。只在原主记录吻合、槽里也没附件时清掉旧占位。
      if (!side && validProject(m.project) && legacyMainMatches(absent(projectParts(m.project, id).file), m)) {
        removeSlot(slot);
        return null;
      }
      return m; // 证据不足时不动原路径
    }
    if (!main.isFile() || (side && !side.isDirectory())) throw new Error(`Invalid legacy trash files: ${id}`);
    const project = validProject(m.project) ? m.project : projectSlug(realWorkspace());
    // 老版没有事务。完整槽位可以升级，旧版漏在项目目录里的附件不能凭 SID 判定归属。
    m = { ...m, project, tx: { v: 1, phase: "notify", file: fileId(main), side: fileId(side), ...(!side ? { legacyNoSide: true } : {}) } };
    if (m.total == null) m.total = m.size + (side ? dirBytes(sideIn(slot)) : 0);
    writeTrash(slot, m);
  }
  if (m.tx.phase === "moving") m = settleTrashMove(slot, m);
  else if (m.tx.phase === "restoring") m = settleRestore(slot, m);
  if (hooks && m?.tx?.phase === "notify") m = completeTrash(slot, m);
  return m;
}
/** 只能在网关拿到主端口后跑：先修文件供队列恢复使用，再在队列恢复之后重放通知。 */
export function recoverTrash({ hooks = true } = {}) {
  for (const id of trashIds()) {
    if (SID_BUSY.has(id)) continue;
    try { reconcileSlot(id, hooks); } catch (e) { log(`回收站恢复失败 ${id}: ${e.message}`); }
  }
}
function restoreUnlocked(id) {
  const slot = slotOf(id), before = readTrash(slot, id);
  let meta = reconcileSlot(id, false);
  if (!meta) return before?.tx?.phase === "restoring" ? { ok: true } : { ok: false, error: "not found" };
  if (meta.tx?.phase === "purging") return { ok: false, error: "purge_pending" };
  const target = validProject(meta.project) ? meta.project : projectSlug(realWorkspace());
  const { dir, file, side } = projectParts(target, id);
  const mf = mainIn(slot, id), sd = sideIn(slot), main = absent(mf), attached = absent(sd);
  if (sessionBusy(id)) return { ok: false, error: "busy" };
  if (hasLiveCopy(id)) {
    // 老版先放回主记录留下的附件尾巴：只在原项目、记录身份吻合、附件目标空着时补回。
    if (main || !attached?.isDirectory() || absent(side) || hasLiveCopy(id, target)) return { ok: false, error: "exists" };
    const live = absent(file);
    if (!live?.isFile() || (meta.tx ? fileId(live) !== meta.tx.file || fileId(attached) !== meta.tx.side : !legacyRestoreTail(slot, meta)))
      return { ok: false, error: "exists" };
    if (!meta.tx) notifyTrash(id);  // 旧版有可能没跑完 post-commit 钩子；失败时槽位仍可辨认、重试
    if (!saveRestoreMeta(meta)) return { ok: false, error: "write_failed" };
    const normalized = meta.tx ? meta : { ...meta, tx: { v: 1, file: fileId(live), side: fileId(attached) } };
    const restoring = setTrashPhase(slot, normalized, "restoring", { target });
    settleRestore(slot, restoring);
    return { ok: true };
  }
  if (!main) return { ok: false, error: "not found" };
  if (fileId(main) !== meta.tx.file || fileId(attached) !== meta.tx.side) throw new Error(`Trash files changed: ${id}`);
  if (absent(side)) {
    // 旧版「主记录已进回收站、附件还留在项目目录」的中断状态：那目录正是没搬完的附件（主记录在格子里
    // 说明没有同号活副本），恢复时认作本会话附件、只搬回主记录，别让用户卡在无法恢复也无法清理（复核 P2-2）
    if (!(meta.tx?.legacyNoSide && !attached)) return { ok: false, error: "exists" }; // 不能吃掉早期留下的附件或同号导入正在写的数据
  }
  if (meta.tx.phase === "notify") meta = completeTrash(slot, meta);
  fs.mkdirSync(dir, { recursive: true });
  syncDir(PATHS.projects);
  const restoring = setTrashPhase(slot, meta, "restoring", { target });
  if (!saveRestoreMeta(meta)) {
    settleRestore(slot, restoring);
    return { ok: false, error: "write_failed" };
  }
  try {
    if (attached) moveTrashEntry(sd, side, meta.tx.side);
    moveTrashEntry(mf, file, meta.tx.file);
  } catch (e) {
    try { settleRestore(slot, restoring); } catch (err) { throw new Error(`恢复失败，等待恢复 ${id}: ${e.message}; ${err.message}`, { cause: e }); }
    throw e;
  }
  syncMove(slot, dir);
  finishRestore(slot, restoring, file);
  return { ok: true };
}
export function restoreSession(id) {
  if (!validTrashId(id)) return { ok: false, error: "bad id" };
  if (SID_BUSY.has(id)) return { ok: false, error: "busy" };
  return restoreUnlocked(id);
}

async function purgeUnlocked(id) {
  const { forgetBookmarks, forgetSessModel } = requirePurgeCleanupPort();
  const slot = slotOf(id);
  let meta = reconcileSlot(id, false);
  if (!meta) return false;
  if (!meta.tx) throw new Error(`Cannot purge an incomplete legacy trash slot: ${id}`);
  if (sessionBusy(id)) throw trashError("busy", tz("这个会话正在生成中。"));
  poolPort().closeSession(id);
  let detached = hasLiveCopy(id);
  if (!detached) {
    const arch = await housekeepPort().archiveBeforePurge({ sessionId: id, cwd: meta.cwd });
    if (!arch.ok) throw trashError("archive_failed", tz("归档 Codex 线程失败，已保留回收站条目供重试：{msg}", { msg: arch.error || "archive_failed" }));
    if (sessionBusy(id)) throw trashError("busy", tz("这个会话正在生成中。"));
    detached = hasLiveCopy(id);
  }
  if (meta.tx.phase === "notify" && !detached) meta = completeTrash(slot, meta);
  if (meta.tx.phase !== "purging") {
    const main = mainIn(slot, id), side = sideIn(slot);
    if (fileId(absent(main)) !== meta.tx.file || fileId(absent(side)) !== meta.tx.side) throw new Error(`Trash files changed: ${id}`);
    if (!detached && meta.tx.legacyNoSide && absent(projectParts(meta.project, id).side))
      throw new Error(`旧回收站条目的附件仍在项目目录，无法确认归属：${id}`);
    // 同号已经有活会话，清理范围只能是回收站这格，不能碰共用的文件和状态表。
    meta = setTrashPhase(slot, meta, "purging", { files: detached ? [] : cleanupFiles(id, meta), detached });
  }
  if (detached && !meta.tx.detached) meta = setTrashPhase(slot, meta, "purging", { detached: true });
  // 换名成功但 fsync 失败后的重试也要先确认意图持久化，不能留下看似可恢复的半格。
  syncDir(slot);
  if (!meta.tx.detached) {
    for (const [f, want] of meta.tx.files) removeCleanupFile(f, want);
    for (const [name, forget] of [["bookmarks", forgetBookmarks], ["misc", forgetMisc], ["session model", forgetSessModel], ["seal", forgetSeal]]) {
      if (!runSyncPurgeCleanup(name, forget, id)) throw trashError("write_failed", `回收站清理失败 ${id}: ${name}`);
    }
    if (stateUnread(ORPHAN_FILE) && !loadOrphans()) throw trashError("write_failed", `回收站清理失败 ${id}: orphan messages`);
    if (ORPHAN_HEADS.has(id)) {
      const before = ORPHAN_HEADS.get(id);
      ORPHAN_HEADS.delete(id);
      if (!saveOrphans()) { ORPHAN_HEADS.set(id, before); throw trashError("write_failed", `回收站清理失败 ${id}: orphan messages`); }
    }
    UNDO.delete(id);
    syncDir(CFG.home);
  }
  if (meta.tx.side) removeCleanupFile(sideIn(slot), meta.tx.side, true);
  removeCleanupFile(mainIn(slot, id), meta.tx.file, true);
  removeSlot(slot);
  if (!meta.tx.detached && UUID_RE.test(id)) {
    const brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", id);
    await fs.promises.rm(brainDir, { recursive: true, force: true }).catch((e) => log(`[sessionops] 清理 brain 目录失败：${e?.message || e}`));
  }
  return true;
}

export async function purgeTrash(ids) {
  requirePurgeCleanupPort();
  let n = 0;
  const failed = [], selected = [];
  // 一次批量操作先锁住整批：等待前一条清理时，后面的槽位不能被恢复又换成同 ID 的新一代。
  for (const id of new Set(ids)) {
    if (!validTrashId(id)) continue;
    if (SID_BUSY.has(id)) { failed.push(`${id}: busy`); continue; }
    selected.push([id, holdTrashId(id)]);
  }
  for (const [id, release] of selected) {
    try { if (await purgeUnlocked(id)) n++; }
    catch (e) { failed.push(`${id}: ${e.message}`); }
    finally { release(); }
  }
  if (failed.length) throw Object.assign(new Error(`回收站清理失败：${failed.join("；").slice(0, 500)}`), { purged: n });
  return n;
}

/** 回收站里放满 30 天的自动清掉，也重试已经确认但未收口的彻底删除。 */
export async function expireTrash() {
  try {
    recoverTrash();
    const cut = Date.now() - TRASH_KEEP_DAYS * 86400000;
    const old = listTrash().filter((m) => !SID_BUSY.has(m.id) && (m.purgePending || m.deletedAt < cut)).map((m) => m.id);
    if (old.length) log(`回收站：清掉 ${await purgeTrash(old)} 个会话`);
    for (const f of readDirIfPresent(EDITS_DIR)) {
      const p = path.join(EDITS_DIR, f.name);
      try {
        if (f.name === ".rollouts") {
          for (const sub of readDirIfPresent(p)) {
            const sp = path.join(p, sub.name);
            try {
              if (fs.lstatSync(sp).mtimeMs < cut) fs.rmSync(sp, { recursive: true, force: true });
            } catch (se) {
              if (se?.code !== "ENOENT") log(`清理过期撤回 rollout 备份失败 (${sub.name}): ${se?.message || se}`);
            }
          }
          if (readDirIfPresent(p).length === 0) fs.rmSync(p, { recursive: true, force: true });
          continue;
        }
        if (fs.lstatSync(p).mtimeMs < cut) {
          fs.rmSync(p, { recursive: true, force: true });
          removeCodexRolloutBackup(EDITS_DIR, f.name);
        }
      } catch (e) {
        if (e?.code !== "ENOENT") log(`清理过期撤回备份失败 (${f.name}): ${e?.message || e}`);
      }
    }
  } catch (e) { log("回收站清理失败: " + e.message); }
}

/** 导出：manifest.json + sessions/<id>.jsonl + sessions/<id>/…（子代理/rollout 等，流式压缩，gw/bigfile.mjs） */
export async function exportSessions(ids) {
  const entries = [], list = [];
  const walk = (dir, rel) => {
    for (const d of fs.readdirSync(dir, { withFileTypes: true })) {
      const f = path.join(dir, d.name);
      if (d.isDirectory()) walk(f, rel + "/" + d.name);
      else if (d.isFile()) entries.push({ name: rel + "/" + d.name, file: f });
    }
  };
  for (const id of ids) {
    const found = findSessionFile(id);
    if (!found) continue;
    const meta = peekSession(found.file);
    entries.push({ name: `sessions/${id}.jsonl`, file: found.file });
    const side = path.join(PATHS.projects, found.project, id);
    if (fs.existsSync(side)) walk(side, `sessions/${id}`);
    const ro = collectCodexExportRollouts(id);
    if (ro.entries.length) entries.push(...ro.entries);
    list.push({ id, title: NAMES[id] || meta.title, renamed: !!NAMES[id], cwd: meta.cwd, mtime: Math.floor(fs.statSync(found.file).mtimeMs), ...(ro.rollouts.length ? { rollouts: ro.rollouts } : {}) });
  }
  if (!list.length) throw new Error(tz("没有可导出的会话"));
  entries.unshift({ name: "manifest.json", data: JSON.stringify({ format: "cccodroid-sessions", version: 1, exportedAt: Date.now(), sessions: list }, null, 1) });
  const base = process.env.CCAPP_SHARED && fs.existsSync(process.env.CCAPP_SHARED) ? process.env.CCAPP_SHARED : CFG.home;
  const dir = path.join(base, "exports");
  fs.mkdirSync(dir, { recursive: true });
  if (fs.lstatSync(dir).isSymbolicLink()) throw new Error(tz("导出目录是个软链接，不往里写"));
  if (freeBytes(dir) < (256 << 20)) throw new Error(tz("存储空间不够了"));
  const stamp = new Date().toISOString().slice(0, 19).replace(/[-:]/g, "").replace("T", "-");
  // 先占名字，再写同目录临时文件，写完再换名：写到一半失败不会在导出目录里留下半截 zip，
  // 也不会毁掉已有导出（197-9.9）。占位和临时文件都用 O_EXCL + O_NOFOLLOW，不跟软链（11-03 审查 L-1）
  const file = reserveExportFile(dir, stamp);
  if (!file) throw new Error(tz("导出目录里同名文件太多了"));
  const C = fs.constants;
  let tmp = null, fd;
  try {
    tmp = file + ".part-" + process.pid + "-" + Math.random().toString(16).slice(2, 6);
    fd = fs.openSync(tmp, C.O_WRONLY | C.O_CREAT | C.O_EXCL | (C.O_NOFOLLOW || 0), 0o600);
  } catch (e) { try { fs.rmSync(file, { force: true }); } catch { /* 清理失败的导出占位文件，不覆盖主错误 */ } throw e; }
  let bytes;
  try {
    bytes = await zipToFile(tmp, entries, fd);
    fs.renameSync(tmp, file);   // 覆盖自己占住的空文件
  } catch (e) {
    try { fs.rmSync(tmp, { force: true }); } catch { /* 清理失败的导出临时压缩包，不覆盖主错误 */ }
    try { fs.rmSync(file, { force: true }); } catch { /* 清理失败的导出目标占位文件，不覆盖主错误 */ }
    throw e;
  }
  return { file, count: list.length, bytes };
}

/** 导入：一律落进当前工作区（cwd 改写成本机工作区，--resume 才找得到）；同 id 已有的跳过。
 *  file 是已经落盘的会话包（路由把请求体直接写到盘上）。逐条按字节范围解到目标位置，主记录边解边改 cwd；
 *  解出来的总量不许吃到只剩 512 MB 空间（目录里写的大小可能是假的，按实际解出来的扣） */
export async function importSessions(file) {
  const ents = zipEntries(file);
  const man = ents.find((e) => e.name === "manifest.json");
  let manifest = {};
  try {
    if (!man || man.usize > (16 << 20)) throw 0;
    const tmp = file + ".manifest";
    await zipExtract(file, man, tmp, { left: 16 << 20 });
    try { manifest = JSON.parse(fs.readFileSync(tmp, "utf8")); } finally { fs.rmSync(tmp, { force: true }); }
  } catch { throw new Error(tz("缺少 manifest.json，不是会话包")); }
  if (manifest.format !== "cccodroid-sessions") throw new Error(engineProfile(getEngineName()).isCodex ? tz("不是 Codnexture 会话包") : tz("不是 HachiNeo 会话包"));
  if (!Array.isArray(manifest.sessions) || manifest.sessions.length > 5000) throw new Error(tz("会话包里的会话太多了，分几次导入"));
  // 条目按名字、按会话目录先分好：以前每个会话都把全部条目扫一遍，会话多、条目多时卡住网关（11-03 审查 L-3）
  const byName = new Map(), bySide = new Map();
  for (const e of ents) {
    byName.set(e.name, e);
    const m = /^sessions\/([^/]+)\//.exec(e.name);
    if (m) (bySide.get(m[1]) || bySide.set(m[1], []).get(m[1])).push(e);
  }
  const ws = realWorkspace();
  const dir = path.join(PATHS.projects, projectSlug(ws));
  fs.mkdirSync(dir, { recursive: true });
  const budget = { left: freeBytes(dir) - (512 << 20) };
  if (budget.left <= 0) throw new Error(tz("存储空间不够了"));
  const res = { imported: [], skipped: [] };
  const fixCwd = (l) => {
    if (!l.includes('"cwd"')) return l;
    try { const ev = JSON.parse(l); if (ev.cwd) ev.cwd = ws; return JSON.stringify(ev); } catch { return l; }
  };
  // 后面某条坏了会抛错跳出：前面已经放好的几条，标题照样要落盘（#98 03-002），并告诉前端放好了哪些
  let namesSaved = true;
  // 标题只补不覆盖：同 ID 的正文已经在本地（重试导入、回收站里恢复出来）时也走这里；本地已有的用户标题不动 —— BUG-P03
  const absorbMeta = (s, id) => { if (s.renamed && s.title) absorbImportedTitle(id, s.title); };
  try { for (const s of manifest.sessions || []) {
    const id = String(s.id || "");
    if (!validTrashId(id)) continue;
    const main = byName.get(`sessions/${id}.jsonl`);
    if (!main) continue;
    // 彻底删除、恢复和两个同号导入不能在解包期间交错。失败的删除在发布新会话前先收口，
    // 否则旧档案/封签/文件检查点仍按 SID 共用，后续重试就分不清新旧。
    while (SID_BUSY.has(id)) await SID_BUSY.get(id);
    const release = holdTrashId(id);
    try {
      if (absent(slotOf(id))) {
        const pending = reconcileSlot(id, false);
        if (pending?.tx?.phase === "purging") await purgeUnlocked(id);
        else if (pending && !hasLiveCopy(id)) {
          const restored = restoreUnlocked(id);
          if (!restored.ok) throw new Error(`恢复回收站会话失败 ${id}: ${restored.error}`);
        }
      }
      if (hasLiveCopy(id)) { absorbMeta(s, id); res.skipped.push(id); continue; }
      const dst = path.join(dir, id + ".jsonl"), side = path.join(dir, id), hadSide = fs.existsSync(side);
      try {
        // 先解到临时名，整条会话（含子代理记录）都解完再改名：中途失败不留半截会话
        await zipExtract(file, main, dst + ".part", budget, fixCwd);
        const pre = `sessions/${id}/`;
        for (const e of bySide.get(id) || []) {
          if (!e.name.startsWith(pre)) continue;
          const rel = e.name.slice(pre.length);
          if (rel.split("/").some((x) => !x || x === "." || x === "..")) continue;   // 防目录穿越
          const out = path.join(side, rel);
          fs.mkdirSync(path.dirname(out), { recursive: true });
          await zipExtract(file, e, out, budget);
        }
        if (hasLiveCopy(id)) throw occupied();
        fs.renameSync(dst + ".part", dst);
      } catch (err) {
        fs.rmSync(dst + ".part", { force: true });
        if (!hadSide && !hasLiveCopy(id)) fs.rmSync(side, { recursive: true, force: true });
        throw err;
      }
      // 导入的会话按 mtime 排：沿用包里的旧时间会被排到最近 150 条之外、折进旧月份，用户看不到（196-会话.5）。
      // 改成「现在导入的」，列表里立刻能看到
      try { const now = new Date(); fs.utimesSync(dst, now, now); } catch (e) { log(`[sessionops] 更新导入会话时间戳失败：${e?.message || e}`); }
      sealSession(id, dst, { flag: "imported" });   // 包里的历史谁都能写：第一次接着聊时提醒模型（见 integrity.mjs）
      revokePeerConversationBySessionId(id, "imported");
      absorbMeta(s, id);
      noteManaged(id);    // 用户自己导进来的，当应用会话
      res.imported.push(id);
    } finally { release(); }
  } } catch (e) { e.imported = res.imported; throw e; }
  finally {
    namesSaved = saveNames();
  }
  // 标题没落盘：正文已经导进来了，别让接口回 200 就完事，调用方要把这条提示给用户（FIND-014、BUG-P03）
  if (!namesSaved) { res.titleWarning = true; log("导入会话：自定义标题没写进去（存储满了或没有权限）"); }
  return res;
}
