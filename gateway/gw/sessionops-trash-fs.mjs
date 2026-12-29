// ─────────────────────────────────────────────────────────────────────
//  sessionops-trash-fs.mjs —— 回收站槽位校验、目录同步与彻底清理路径辅助（L2 层）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, PREFIX, SID_RE, log, tz } from "./config.mjs";
import { agentsDir } from "./agents.mjs";
import { isObj } from "./statefile.mjs";
import { housekeepPort } from "./engine-port.mjs";

export function trashDir() { return path.join(CFG.home, ".ccapp-trash"); }
export function editsDir() { return path.join(trashDir(), ".edits"); }
export const TRASH_DIR = trashDir();
export const EDITS_DIR = path.join(TRASH_DIR, ".edits");

export function dirBytes(dir) {
  let total = 0, ents = [];
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch { return 0; }
  for (const e of ents) {
    const f = path.join(dir, e.name);
    try {
      if (e.isDirectory()) total += dirBytes(f);
      else total += fs.lstatSync(f).size;
    } catch (err) {
      if (err?.code !== "ENOENT") log(`[sessionops] 统计目录体积跳过 ${f}：${err?.message || err}`);
    }
  }
  return total;
}

export function isTrashPhase(p) { return p === "moving" || p === "notify" || p === "ready" || p === "restoring" || p === "purging"; }
export function validTrashId(id) { return typeof id === "string" && id !== ".edits" && SID_RE.test(id); }
export function validProject(name) { return typeof name === "string" && /^(?!\.+$)[A-Za-z0-9._-]{1,255}$/.test(name); }
export function validName(name) { return typeof name === "string" && name && name !== "." && name !== ".." && !/[/\\\0]/.test(name); }
export function isEditFor(name, id) { return name.startsWith(id + ".") && /^\d+\.jsonl$/.test(name.slice(id.length + 1)); }
export function absent(f) { try { return fs.lstatSync(f, { bigint: true }); } catch (e) { if (e.code === "ENOENT") return null; throw e; } }
export function fileId(st) { return st ? `${st.dev}:${st.ino}` : null; }
export function validFileId(s) { return typeof s === "string" && /^\d+:\d+$/.test(s); }
export function slotOf(id) { return path.join(trashDir(), id); }
export function mainIn(slot, id) { return path.join(slot, id + ".jsonl"); }
export function sideIn(slot) { return path.join(slot, "dir"); }
export function metaIn(slot) { return path.join(slot, "meta.json"); }

export function syncDir(dir) {
  const fd = fs.openSync(dir, fs.constants.O_RDONLY | fs.constants.O_DIRECTORY);
  try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
}

export function trashError(code, message) { return Object.assign(new Error(message), { code }); }
export const occupied = () => trashError("exists", tz("同名会话已存在"));

export function removeSlot(slot) {
  for (const n of fs.readdirSync(slot)) {
    if (n === "meta.json") continue;
    if (!/^\.meta\.json\.tmp-[\da-z-]+$/.test(n)) throw new Error(`Trash slot still contains data: ${path.basename(slot)}`);
    fs.rmSync(path.join(slot, n));
  }
  syncDir(slot);
  fs.rmSync(metaIn(slot), { force: true });
  fs.rmdirSync(slot);
  syncDir(TRASH_DIR);
}

export function moveTrashEntry(src, dst, want) {
  if (fileId(absent(src)) !== want) throw new Error(`Trash source changed: ${path.basename(src)}`);
  if (absent(dst)) throw occupied();
  fs.renameSync(src, dst);
}

export function syncMove(slot, dir) { syncDir(dir); syncDir(slot); }

export function projectParts(project, id) {
  const dir = path.join(PATHS.projects, project);
  return { dir, file: path.join(dir, id + ".jsonl"), side: path.join(dir, id) };
}

export function trashIds() {
  try { return fs.readdirSync(TRASH_DIR).filter(validTrashId); }
  catch (e) { if (e.code === "ENOENT") return []; throw e; }
}

export function hasLiveCopy(id, except) {
  let dirs;
  try { dirs = fs.readdirSync(PATHS.projects, { withFileTypes: true }); }
  catch (e) { if (e.code === "ENOENT") return false; throw e; }
  return dirs.some((d) => d.isDirectory() && d.name !== except && !!absent(projectParts(d.name, id).file));
}

export function claudeTmpRoot() { return path.join(PREFIX ? path.join(PREFIX, "tmp") : CFG.home, "claude-" + process.getuid()); }

export function readDirIfPresent(dir) {
  try { return fs.readdirSync(dir, { withFileTypes: true }); }
  catch (e) { if (e.code === "ENOENT") return []; throw e; }
}

export function exactCleanupPaths({ id, cwd }) {
  const c = (...parts) => path.join(CFG.home, ".claude", ...parts);
  const files = [c("file-history", id), c("session-env", id), c("tasks", id), c("debug", id + ".txt"), ...housekeepPort().engineExtraSessionCleanupPaths({ id, home: CFG.home })];
  if (typeof cwd === "string" && path.isAbsolute(cwd) && validName(id.slice(0, 8))) files.push(path.join(cwd, ".cccodroid", "agents", id.slice(0, 8)), agentsDir(cwd, id));
  return files;
}

export function cleanupPathOk(file, meta) {
  if (typeof file !== "string" || !path.isAbsolute(file) || path.normalize(file) !== file) return false;
  const { id } = meta;
  const tmp = path.relative(claudeTmpRoot(), file).split(path.sep);
  return exactCleanupPaths(meta).includes(file) ||
    (path.dirname(file) === editsDir() && isEditFor(path.basename(file), id)) ||
    (tmp.length === 2 && validName(tmp[0]) && tmp[1] === id);
}

export function cleanupFiles(id, meta) {
  const files = exactCleanupPaths(meta), head = id.slice(0, 8);
  if (typeof meta.cwd === "string" && path.isAbsolute(meta.cwd) && validName(head)) {
    const collision = trashIds().some((x) => x !== id && x.startsWith(head)) || readDirIfPresent(PATHS.projects).some((d) =>
      d.isDirectory() && readDirIfPresent(path.join(PATHS.projects, d.name)).some((s) => s.name.startsWith(head) && s.name.endsWith(".jsonl") && s.name !== id + ".jsonl"));
    if (collision) files.length -= 2;
  }
  for (const d of readDirIfPresent(claudeTmpRoot())) if (d.isDirectory() && validName(d.name)) files.push(path.join(claudeTmpRoot(), d.name, id));
  for (const d of readDirIfPresent(EDITS_DIR)) if (isEditFor(d.name, id)) files.push(path.join(EDITS_DIR, d.name));
  return [...new Set(files)].flatMap((f) => { const st = absent(f); return st ? [[f, fileId(st)]] : []; });
}

export function removeCleanupFile(file, want, strict = false) {
  const st = absent(file);
  if (st && fileId(st) !== want) { if (strict) throw new Error(`Trash file changed: ${path.basename(file)}`); return; }
  if (st) fs.rmSync(file, { recursive: true, force: true });
  const dir = path.dirname(file);
  if (absent(dir)) syncDir(dir);
}

export function freeBytes(dir) {
  try { const s = fs.statfsSync(dir); return s.bavail * s.bsize; } catch { return Infinity; }
}

/** 按顺序用 O_EXCL 占位导出文件名，避免同秒并发导出互相覆盖（FIND-030）；写失败时调用方删除占位文件 */
export function reserveExportFile(dir, stamp) {
  const C = fs.constants;
  for (let k = 1; k < 100; k++) {
    const f = path.join(dir, k === 1 ? `sessions-${stamp}.zip` : `sessions-${stamp}-${k}.zip`);
    let fd;
    try { fd = fs.openSync(f, C.O_WRONLY | C.O_CREAT | C.O_EXCL | (C.O_NOFOLLOW || 0), 0o600); }
    catch (e) { if (e.code === "EEXIST") continue; throw e; }
    try { fs.closeSync(fd); } catch { /* 占位文件创建成功后关闭描述符失败不阻塞后续写入 */ }
    return f;
  }
  return null;
}

export function readTrash(slot, id) {
  const st = absent(slot);
  if (!st) return null;
  if (!st.isDirectory()) throw new Error(`Invalid trash slot: ${id}`);
  const mp = metaIn(slot), mst = absent(mp);
  if (!mst) {
    if (fs.readdirSync(slot).every((n) => /^\.meta\.json\.tmp-[\da-z-]+$/.test(n))) return null;
    throw new Error(`Trash metadata missing: ${id}`);
  }
  if (!mst.isFile()) throw new Error(`Invalid trash metadata: ${id}`);
  const m = JSON.parse(fs.readFileSync(mp, "utf8"));
  if (!isObj(m) || m.id !== id) throw new Error(`Invalid trash metadata: ${id}`);
  const tx = m.tx;
  if (tx !== undefined && (!isObj(tx) || tx.v !== 1 || !isTrashPhase(tx.phase) ||
      !validFileId(tx.file) || (tx.side !== null && !validFileId(tx.side)) || !validProject(m.project) ||
      (tx.phase === "restoring" && !validProject(tx.target)) ||
      (tx.phase === "purging" && (!Array.isArray(tx.files) || tx.files.some((f) => !Array.isArray(f) || !cleanupPathOk(f[0], m) || !validFileId(f[1]))))))
    throw new Error(`Invalid trash transaction: ${id}`);
  return m;
}

// 旧版没有 inode，只认原项目里大小、时间均吻合的记录。
export function legacyMainMatches(st, meta) {
  return st?.isFile() && Number(st.size) === meta.size && Math.abs(Number(st.mtimeNs) / 1e6 - meta.mtime) < 1;
}

export function legacyRestoreTail(slot, meta) {
  const { id, project } = meta;
  if (!validProject(project) || !Number.isFinite(meta.mtime) || hasLiveCopy(id, project)) return false;
  const { file, side } = projectParts(project, id);
  return !absent(mainIn(slot, id)) && absent(sideIn(slot))?.isDirectory() && !absent(side) && legacyMainMatches(absent(file), meta);
}

/** 只把有证据的槽位当成明确删除，读错不能触发任何撤销。 */
export function trashPresence(id) {
  if (!validTrashId(id)) return "missing";
  const slot = slotOf(id);
  try {
    const m = readTrash(slot, id);
    if (!m) return "missing";
    const st = absent(mainIn(slot, id));
    const tx = m.tx;
    if (tx && tx.phase !== "purging" && (tx.phase === "moving" || tx.phase === "restoring" || fileId(st) !== tx.file)) return "unreadable";
    if (st?.isFile() || tx?.phase === "purging") return hasLiveCopy(id) ? "unreadable" : "present";
    return !tx && legacyRestoreTail(slot, m) ? "present" : "missing";
  } catch { return "unreadable"; }
}
export const inTrash = (id) => trashPresence(id) === "present";

export function listTrash({ strict = false } = {}) {
  const out = [];
  for (const id of trashIds()) {
    try {
      const slot = slotOf(id), m = readTrash(slot, id);
      if (!m || (!m.tx && !absent(mainIn(slot, id)) && !legacyRestoreTail(slot, m))) continue;
      const { tx, ...item } = m;
      if (tx?.phase === "purging") item.purgePending = true;
      out.push({ ...item, size: m.total ?? m.size });   // 老条目没有 total，仍报主记录大小
    } catch (e) {
      // 单格读错不挡住其他会话；用户明确选「清空」时不能跳过故障还报成功。
      if (strict) throw e;
      log(`回收站条目读不了 ${id}: ${e.message}`);
    }
  }
  return out.sort((a, b) => b.deletedAt - a.deletedAt);
}

export function isDirPath(d) {
  try { return fs.statSync(d).isDirectory(); } catch { return false; }
}
