import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PATHS, PREFIX, SID_RE, log, tz } from "./config.mjs";
export { SID_RE } from "./config.mjs";
import { NAMES, PINS, absorbImportedTitle, bindPurgeCleanupPort, clearSessionMeta, findSessionFile, forgetMisc, invalidatePeekCache, isPurgeCleanupPortBound, peekSession, realWorkspace, requirePurgeCleanupPort, restoreSessionMeta, runSyncPurgeCleanup, saveNames } from "./session-meta.mjs";
export { bindPurgeCleanupPort, isPurgeCleanupPortBound, realWorkspace };
import { agentsDir } from "./agents.mjs";
import { LAST_SESSION, TRASH_HOOKS, forgetSession, runOfSession } from "./runs.mjs";
import { checkSession, forgetSeal, neutralizeMarkers, resealAfterEdit, sealSession, isInjected } from "./integrity.mjs";
import { forEachLine, lineWriter, zipEntries, zipExtract, zipToFile } from "./bigfile.mjs";
import { isObj, loadState, saveState, stateUnread } from "./statefile.mjs";
import { noteManaged } from "./sessmanaged.mjs";
import { getEngineName, housekeepPort, poolPort } from "./engine-port.mjs";
import { publish } from "./bus.mjs";
import { hasImageAtRef } from "./transcript.mjs";
import { projectSlug } from "./project-dir.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { clearHistorySyncNote } from "./pathnote.mjs";
import { isHistoryTxLocked } from "./session-history-tx.mjs";
import { collectCodexExportRollouts, removeCodexRolloutBackup } from "./session-rollout.mjs";
import { revokePeerConversationBySessionId } from "./peer-sessions.mjs";
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export const SESSION_MUTATING = new Set();
const sessionBusy = (id) => Boolean(SESSION_MUTATING.has(id) || runOfSession(id) || poolPort().hasIdleBurst(id) || isHistoryTxLocked(id));

// ── 会话管理：回收站 / 导出 / 导入 ─────────────────────────────────────
// 回收站放在 claude 的 projects 目录之外（它看不见，--resume 也就找不回来），同一文件系统，挪进挪出都是 rename。
// 每个会话一格：<id>.jsonl + 同名目录（子代理、超长工具结果）+ meta.json（原项目目录、标题、删除时间）。
function trashDir() { return path.join(CFG.home, ".ccapp-trash"); }
function editsDir() { return path.join(trashDir(), ".edits"); }
const TRASH_DIR = trashDir();
export const TRASH_KEEP_DAYS = 30;

// ── 定位某一轮用户输入（供删消息使用）────────────────────────────────
const turnNorm = (t) => String(t || "").replace(/\[图片\]/g, "").replace(/\s+/g, " ").trim();
export function turnUserText(ev) {
  if (!ev || ev.type !== "user" || ev.isSidechain || ev.isMeta || ev.isCompactSummary) return null;
  const c = ev.message?.content;
  if (typeof c === "string") return c && !isInjected(c) ? c : null;
  if (!Array.isArray(c)) return null;
  const texts = c.filter((x) => x.type === "text" && x.text && !isInjected(x.text)).map((x) => x.text);
  // 「图片随消息发」时原话里已有 @图片路径（含带空格引号形态），不再补一行 [图片]
  if (c.some((x) => x.type === "image") && !texts.some(hasImageAtRef)) texts.push("[图片]");
  return texts.length ? texts.join("\n") : null;
}

// ── 删消息 / 回收站 / 导出导入 ────────────────────────────────────────
// 界面给了这条消息的 uuid（从历史读出来的都有）就按 uuid 认；原文 + 后面还有几条只是兜底：
// 只读了中间一段时界面数不全后面的条数，同样的话问过两次就可能认到另一轮（审查 #49 P1-2）
export function locateUserTurn(id, userText, after, uuid = "") {
  const found = findSessionFile(id);
  if (!found) return { ok: false, status: 404, message: tz("找不到这个会话。") };
  const users = [], userByUuid = new Map();
  const count = forEachLine(found.file, (line, i) => {
    const hasTurnMeta = line.includes('"engineTurnId"') || line.includes('"engineThreadId"');
    if ((!line.includes('"user"') && !hasTurnMeta) || line.includes(',"toolUseResult":')) return;
    let ev; try { ev = JSON.parse(line); } catch { return; }
    if (ev?.type === "assistant" && (typeof ev.engineTurnId === "string" || typeof ev.engineThreadId === "string")) {
      const owner = userByUuid.get(ev.parentUserUuid) || userByUuid.get(ev.parentUuid);
      if (owner && !owner.engineTurnId && typeof ev.engineTurnId === "string" && ev.engineTurnId.trim()) owner.engineTurnId = ev.engineTurnId.trim();
      if (owner && !owner.engineThreadId && typeof ev.engineThreadId === "string" && ev.engineThreadId.trim()) owner.engineThreadId = ev.engineThreadId.trim();
      return;
    }
    const t = turnUserText(ev);
    if (t == null) return;
    const n = turnNorm(t);
    const entry = {
      i, h: crypto.createHash("sha1").update(n).digest("hex"), t80: Buffer.from(n.slice(0, 80)).toString(), uuid: ev.uuid || null,
      isSteer: Boolean(ev.isSteer || ev.kind === "steer"),
      engineTurnId: typeof ev.engineTurnId === "string" ? ev.engineTurnId.trim() : "",
      engineThreadId: typeof ev.engineThreadId === "string" ? ev.engineThreadId.trim() : "",
      clientUserMessageId: typeof ev.clientUserMessageId === "string" ? ev.clientUserMessageId.trim() : "",
    };
    users.push(entry);
    if (entry.uuid) userByUuid.set(entry.uuid, entry);
  });
  if (uuid) {
    const j = users.findIndex((u) => u.uuid === uuid);
    if (j >= 0) return { ok: true, found, count, users, best: j };
    // 给了 uuid 却对不上：记录变过（压缩、别处改过），按原文猜可能认错轮，宁可让人刷新（#52 P1-2）
    return { ok: false, status: 409, message: tz("在会话记录里找不到这一轮，刷新后再试。") };
  }
  const want = turnNorm(neutralizeMarkers(userText)), head = want.slice(0, 80), wh = crypto.createHash("sha1").update(want).digest("hex");
  const same = (u) => u.h === wh || (head.length >= 8 && (u.t80.startsWith(head) || want.startsWith(u.t80)));
  // 没 uuid 的只会是这次刚发、还在尾巴上的消息，界面数「后面还有几条」是准的：
  // 只有一条同文就是它；好几条同文时必须恰好对上条数，对不上就拒绝，不挑「最接近的」去猜（#52 P1-2）
  const cand = users.map((u, j) => (same(u) ? j : -1)).filter((j) => j >= 0);
  const exact = cand.filter((j) => users.length - 1 - j === (Number(after) || 0));
  const best = cand.length === 1 ? cand[0] : exact.length === 1 ? exact[0] : -1;
  if (!cand.length) return { ok: false, status: 409, message: tz("在会话记录里找不到这一轮，刷新后再试。") };
  if (best < 0) return { ok: false, status: 409, message: tz("这句话在会话里出现了好几次，认不准是哪一轮。重新打开这个会话再试。") };
  return { ok: true, found, count, users, best };
}

export const EDITS_DIR = path.join(TRASH_DIR, ".edits");
const UNDO = new Map();
export function recordUndoEdit(id, entry) { if (entry) UNDO.set(id, entry); else UNDO.delete(id); pruneEdits(id); }
const ORPHAN_FILE = path.join(CFG.home, "ccapp-session-orphans.json");
const ORPHAN_HEADS = new Map();
function loadOrphans() {
  const r = loadState(ORPHAN_FILE, {
    shape: (j) => {
      if (!isObj(j)) return undefined;
      const o = {};
      for (const [k, v] of Object.entries(j)) if (Array.isArray(v)) o[k] = v.filter((x) => typeof x === "string").slice(-200);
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
  const o = {};
  for (const [k, s] of ORPHAN_HEADS) if (s.size) o[k] = [...s].slice(-200);
  const keys = Object.keys(o);
  for (const k of keys.slice(0, Math.max(0, keys.length - 3000))) delete o[k];
  return saveState(ORPHAN_FILE, o, { pretty: false });
}
const EDITS_PER_SID = 20, EDITS_MAX_FILES = 300;
function pruneEdits(sid) {
  let names = [];
  try { names = fs.readdirSync(EDITS_DIR).filter((n) => n !== ".rollouts" && n.endsWith(".jsonl")); } catch { return; }
  const del = (n) => { try { fs.rmSync(path.join(EDITS_DIR, n), { force: true }); } catch {} removeCodexRolloutBackup(EDITS_DIR, n); };
  const mine = names.filter((n) => n.startsWith(sid + ".")).sort();
  for (const n of mine.slice(0, Math.max(0, mine.length - EDITS_PER_SID))) del(n);
  if (names.length <= EDITS_MAX_FILES) return;
  const old = names.map((n) => { let t = 0; try { t = fs.statSync(path.join(EDITS_DIR, n)).mtimeMs; } catch {} return { n, t }; }).sort((a, b) => a.t - b.t);
  for (const { n } of old.slice(0, names.length - EDITS_MAX_FILES)) del(n);
}
const CHAIN_TYPES = new Set(["user", "assistant", "system", "progress", "attachment"]);
export function deleteMessage(id, userText, after, which, uuid = "", replyUuid = "", offs = []) {
  if (sessionBusy(id)) return { ok: false, status: 409, message: tz("这个会话正在生成中，等它答完再删。") };
  const loc = locateUserTurn(id, userText, after, uuid);
  if (!loc.ok) return loc;
  const { found, count, users, best } = loc;
  const from = users[best].i, to = best + 1 < users.length ? users[best + 1].i : count;
  // 第二遍只看这一轮的行：哪些要删、它们各自的父消息
  const drop = new Set(), parentOf = new Map();
  forEachLine(found.file, (l, i) => {
    if (i >= to) return false;
    if (i < from || (which === "user" ? i !== from : i === from) || !l.trim()) return;
    let ev; try { ev = JSON.parse(l); } catch { return; }
    if (which !== "user" && !(CHAIN_TYPES.has(ev.type) && !ev.isSidechain)) return;
    // 回复中途压缩过：压缩边界、压缩提示条和摘要是章节分界，不属于这条回复。删了它章号整体前移、按章号存的题名就套错章（审查 B11）
    if (which !== "user" && (ev.isCompactSummary || ev.isCompactNotice === true || (ev.type === "system" && ev.subtype === "compact_boundary"))) return;
    drop.add(i);
    if (ev.uuid) parentOf.set(ev.uuid, ev.parentUuid ?? null);
  });
  if (!drop.size) return { ok: false, status: 409, message: tz("这条消息在会话记录里没有可删的内容。") };
  // 界面给了回复自己的 uuid：它必须在这一轮要删的行里；而且不能落在「提问已删掉的回复」起点或之后——那时界面把它当成单独一轮，
  // 记录里它却和上一轮的回复连成一片，按轮删会把上一轮的回复一起带走（审查 B04）。重新打开会话后两段画成一个气泡，带的是前一段的 uuid，照常放行
  if (which !== "user" && replyUuid) {
    if (!parentOf.has(replyUuid)) return { ok: false, status: 409, message: tz("这条回复和会话记录对不上，重新打开会话再删。") };
    const heads = ORPHAN_HEADS.get(id), order = [...parentOf.keys()];
    if (heads && order.slice(0, order.indexOf(replyUuid) + 1).some((u) => heads.has(u)))
      return { ok: false, status: 409, message: tz("这条回复的提问已经删掉了，没法再单独删它。撤销刚才的删除，或者先删回复再删提问。") };
  }
  const up = (u) => { let n = 0; while (u && parentOf.has(u) && n++ < 100000) u = parentOf.get(u); return u; };
  poolPort().closeSession(id);
  const bdir = EDITS_DIR;
  fs.mkdirSync(bdir, { recursive: true });
  const backup = id + "." + Date.now() + ".jsonl";
  fs.copyFileSync(found.file, path.join(bdir, backup));
  const dirty = checkSession(id, found.file);          // 改之前先核对，改完重新封签：网关自己改的不算外部改动，原本不干净的也不洗白
  const tmp = found.file + ".tmp-del-" + process.pid + "-" + crypto.randomBytes(6).toString("hex");
  const w = lineWriter(tmp);
  // 界面手里的字节游标（续读起点、各页起止）换算成改写后的位置：删掉的行、改了父链接的行都会让后面的偏移挪动，
  // 拿旧偏移接着往下读会跳过没读的内容（#153-1）。旧偏移 X → 改写后第一条旧起点 ≥ X 的行的新起点
  const want = [...new Set(offs)].filter((x) => Number.isFinite(x) && x >= 0).sort((a, b) => a - b);
  const moved = {};
  let oldAt = 0, newAt = 0, k = 0;
  const put = (s) => { w.write(s); newAt += Buffer.byteLength(s) + 1; };
  try {
    forEachLine(found.file, (l, i) => {
      for (; k < want.length && want[k] <= oldAt; k++) moved[want[k]] = newAt;
      oldAt += Buffer.byteLength(l) + 1;
      if (drop.has(i) || !l.trim()) return;
      if (!parentOf.size || !l.includes("arentUuid")) return put(l);
      let ev; try { ev = JSON.parse(l); } catch { return put(l); }
      let ch = false;
      for (const k of ["parentUuid", "logicalParentUuid"]) if (ev[k] && parentOf.has(ev[k])) { ev[k] = up(ev[k]); ch = true; }
      put(ch ? JSON.stringify(ev) : l);
    });
    for (; k < want.length; k++) moved[want[k]] = newAt;
    w.close();      // flush + fsync 出错也算失败：删临时文件，不发布（BUG-P02）
  } catch (e) {
    // 清理自身别再抛：否则原始错误被盖住、临时文件也留在原处（200-8-04）
    try { w.close(); } catch {}
    try { fs.rmSync(tmp, { force: true }); } catch {}
    throw e;
  }
  fs.renameSync(tmp, found.file);
  resealAfterEdit(id, found.file, dirty);
  invalidatePeekCache(found.file);
  let orphanHead = null;
  if (which === "user") {
    // 记下这一轮回复的起点：之后界面再单独删它，要能认出来（文件已经换掉，按旧行号从备份里找）
    let head = null;
    forEachLine(path.join(bdir, backup), (l, i) => {
      if (head || i <= from || i >= to || !l.trim()) return head ? false : undefined;
      try { const ev = JSON.parse(l); if (ev.uuid && CHAIN_TYPES.has(ev.type) && !ev.isSidechain) head = ev.uuid; } catch {}
    });
    if (head) { orphanHead = head; if (!ORPHAN_HEADS.has(id)) ORPHAN_HEADS.set(id, new Set()); ORPHAN_HEADS.get(id).add(head); saveOrphans(); }
  }
  pruneEdits(id);
  const st = fs.statSync(found.file);
  // 删除单条气泡仅编辑本地展示记录，绝不触发 Codex thread/revert 误撤后续全部轮次
  UNDO.set(id, { backup, size: st.size, mtime: st.mtimeMs, orphanHead, clearHistNote: false });
  log(`删消息 ${id.slice(0, 8)}：第 ${best + 1} 轮的${which === "user" ? "提问" : "回复"}，${drop.size} 行`);
  publish({ type: "session_msg_deleted", sessionId: id, which, removed: drop.size, size: st.size });
  return { ok: true, removed: drop.size, undo: backup, moved, size: st.size };
}
/** 撤销删消息：把备份抄回去。只认这次网关运行里最近一次删除，且之后会话文件没再变过（免得吞掉新的一轮） */
export function undoDelete(id, backup) {
  const u = UNDO.get(id);
  if (!u || u.backup !== backup) return { ok: false, status: 409, message: tz("只能撤销最近一次删除。") };
  if (sessionBusy(id)) return { ok: false, status: 409, message: tz("这个会话正在生成中。") };
  const found = findSessionFile(id), src = path.join(EDITS_DIR, backup);
  if (!found || !fs.existsSync(src)) return { ok: false, status: 404, message: tz("备份已经不在了。") };
  const st = fs.statSync(found.file);
  if (st.size !== u.size || st.mtimeMs !== u.mtime) return { ok: false, status: 409, message: tz("删除之后会话又有了新内容，没法撤销。") };
  poolPort().closeSession(id);
  const dirty = checkSession(id, found.file);
  // 直接 copyFileSync 到活文件会先截断：写一半被杀/满盘会毁掉会话，而备份还在、size/mtime 校验却让重试被 409。
  // 先抄到同目录临时文件，成功后再 rename 替换。
  const tmp = found.file + ".undo-" + process.pid + "-" + crypto.randomBytes(6).toString("hex");
  try { fs.copyFileSync(src, tmp, fs.constants.COPYFILE_EXCL); const fd = fs.openSync(tmp, "r+"); try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); } fs.renameSync(tmp, found.file); }
  catch (e) { try { fs.rmSync(tmp, { force: true }); } catch { /* 清理撤销临时文件失败可忽略 */ } throw e; }
  resealAfterEdit(id, found.file, dirty);
  if (u.clearHistNote) clearHistorySyncNote(id);
  invalidatePeekCache(found.file); UNDO.delete(id);
  if (u.orphanHead) {
    const set = ORPHAN_HEADS.get(id);
    if (set) {
      set.delete(u.orphanHead);
      if (!set.size) ORPHAN_HEADS.delete(id);
      saveOrphans();
    }
  }
  log(`撤销删消息 ${id.slice(0, 8)}`);
  publish({ type: "session_msg_restored", sessionId: id });
  return { ok: true };
}

/** 目录里所有普通文件的大小（不跟软链）：回收站界面按 meta.total 报占用，附件目录以前没算（196-真机.2） */
function dirBytes(dir) {
  let total = 0, ents = [];
  try { ents = fs.readdirSync(dir, { withFileTypes: true }); } catch { return 0; }
  for (const e of ents) {
    const f = path.join(dir, e.name);
    try {
      if (e.isDirectory()) total += dirBytes(f);
      else total += fs.lstatSync(f).size;
    } catch {}
  }
  return total;
}

// meta.json 仍是回收站条目的入口。tx.v=1：moving → notify → ready → restoring 或 purging。
// 文件搬移以 dev/ino 判断实际落点，不靠「上一步写到哪」。notify 是可重放的提交后钩子；
// purging 一旦落盘就不可恢复，条目保留到文件和状态表都清理成功；只读辅助保持函数提升以避免求值顺序依赖。
const SID_BUSY = new Map();   // 跨异步解包与彻底删除互斥；同步搬移不让出事件循环
function isTrashPhase(p) { return p === "moving" || p === "notify" || p === "ready" || p === "restoring" || p === "purging"; }
function validTrashId(id) { return typeof id === "string" && id !== ".edits" && SID_RE.test(id); }
function validProject(name) { return typeof name === "string" && /^(?!\.+$)[A-Za-z0-9._-]{1,255}$/.test(name); }
function validName(name) { return typeof name === "string" && name && name !== "." && name !== ".." && !/[/\\\0]/.test(name); }
function isEditFor(name, id) { return name.startsWith(id + ".") && /^\d+\.jsonl$/.test(name.slice(id.length + 1)); }
function holdTrashId(id) {
  let resolve;
  const done = new Promise((r) => { resolve = r; });
  SID_BUSY.set(id, done);
  return () => { SID_BUSY.delete(id); resolve(); };
}
function absent(f) { try { return fs.lstatSync(f, { bigint: true }); } catch (e) { if (e.code === "ENOENT") return null; throw e; } }
function fileId(st) { return st ? `${st.dev}:${st.ino}` : null; }
function validFileId(s) { return typeof s === "string" && /^\d+:\d+$/.test(s); }
function slotOf(id) { return path.join(trashDir(), id); }
function mainIn(slot, id) { return path.join(slot, id + ".jsonl"); }
function sideIn(slot) { return path.join(slot, "dir"); }
function metaIn(slot) { return path.join(slot, "meta.json"); }
function syncDir(dir) {
  const fd = fs.openSync(dir, fs.constants.O_RDONLY | fs.constants.O_DIRECTORY);
  try { fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
}
function trashError(code, message) { return Object.assign(new Error(message), { code }); }
const occupied = () => trashError("exists", tz("同名会话已存在"));
function writeTrash(slot, meta) {
  if (!saveState(metaIn(slot), meta, { pretty: false })) throw trashError("write_failed", tz("没保存上：存储满了或没有权限"));
  syncDir(slot);
}
function setTrashPhase(slot, meta, phase, extra = {}) {
  const next = { ...meta, tx: { ...meta.tx, phase, ...extra } };
  writeTrash(slot, next);
  return next;
}
function readTrash(slot, id) {
  const st = absent(slot);
  if (!st) return null;
  if (!st.isDirectory()) throw new Error(`Invalid trash slot: ${id}`);
  const mp = metaIn(slot), mst = absent(mp);
  if (!mst) {
    // 崩溃可能留下只建了目录、或只写了一半临时元数据的占位；里面不能有会话数据。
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
function removeSlot(slot) {
  // 事务仍未完成时不能用 rm -r 删整格：meta 必须最后删。调用方先确认数据已搬回 / 删除。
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
function moveTrashEntry(src, dst, want) {
  if (fileId(absent(src)) !== want) throw new Error(`Trash source changed: ${path.basename(src)}`);
  if (absent(dst)) throw occupied();
  fs.renameSync(src, dst);
}
function syncMove(slot, dir) { syncDir(dir); syncDir(slot); }
function projectParts(project, id) {
  const dir = path.join(PATHS.projects, project);
  return { dir, file: path.join(dir, id + ".jsonl"), side: path.join(dir, id) };
}
function trashIds() {
  try { return fs.readdirSync(TRASH_DIR).filter(validTrashId); }
  catch (e) { if (e.code === "ENOENT") return []; throw e; }
}
// existsSync / findSessionFile 把 I/O 失败也当成没有：删按 SID 共用的状态之前不能这样判断。
function hasLiveCopy(id, except) {
  let dirs;
  try { dirs = fs.readdirSync(PATHS.projects, { withFileTypes: true }); }
  catch (e) { if (e.code === "ENOENT") return false; throw e; }
  return dirs.some((d) => d.isDirectory() && d.name !== except && !!absent(projectParts(d.name, id).file));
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
  if (SID_BUSY.has(id) || isHistoryTxLocked(id)) return { ok: false, error: "busy" };
  if (poolPort().hasIdleBurst(id)) return { ok: false, error: "busy", message: tz("这个会话正在生成中。") };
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

const isDirPath = (d) => { try { return fs.statSync(d).isDirectory(); } catch { return false; } };
/** 把会话记录里的 cwd 改写成当前工作区（恢复 / 导入用来让 --resume 找得到）。临时文件 + 换名；改完重新封签 */
function rewriteCwd(file, cwd, sid) {
  const dirty = checkSession(sid, file);
  const tmp = file + ".cwd-" + process.pid + "-" + crypto.randomBytes(6).toString("hex");
  const w = lineWriter(tmp);
  try {
    forEachLine(file, (l) => {
      if (!l.includes('"cwd"')) return w.write(l);
      let out = l;     // BUG-P02：只有解析失败才原样抄，写错照常往外抛
      try { const e = JSON.parse(l); if (e && typeof e.cwd === "string") { e.cwd = cwd; out = JSON.stringify(e); } } catch {}
      w.write(out);
    });
    w.close();      // flush + fsync 出错也算失败：删临时文件，不发布（BUG-P02）
  } catch (e) {
    try { w.close(); } catch {}
    try { fs.rmSync(tmp, { force: true }); } catch {}
    throw e;
  }
  fs.renameSync(tmp, file);
  resealAfterEdit(sid, file, dirty);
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
    try { rewriteCwd(file, realWorkspace(), meta.id); } catch (e) { log(`恢复会话：cwd 改写失败（${e.code || e.message}），保留原 cwd`); }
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
// 旧版没有 inode，只认原项目里大小、时间均吻合的记录。
function legacyMainMatches(st, meta) {
  return st?.isFile() && Number(st.size) === meta.size && Math.abs(Number(st.mtimeNs) / 1e6 - meta.mtime) < 1;
}
function legacyRestoreTail(slot, meta) {
  const { id, project } = meta;
  if (!validProject(project) || !Number.isFinite(meta.mtime) || hasLiveCopy(id, project)) return false;
  const { file, side } = projectParts(project, id);
  return !absent(mainIn(slot, id)) && absent(sideIn(slot))?.isDirectory() && !absent(side) && legacyMainMatches(absent(file), meta);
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

/** claude 放后台命令输出的地方：它的 TMPDIR（claudeEnv 给的 $PREFIX/tmp）下的 claude-<uid> */
export function claudeTmpRoot() { return path.join(PREFIX ? path.join(PREFIX, "tmp") : CFG.home, "claude-" + process.getuid()); }
function readDirIfPresent(dir) {
  try { return fs.readdirSync(dir, { withFileTypes: true }); }
  catch (e) { if (e.code === "ENOENT") return []; throw e; }
}
function exactCleanupPaths({ id, cwd }) {
  const c = (...parts) => path.join(CFG.home, ".claude", ...parts);
  const files = [c("file-history", id), c("session-env", id), c("tasks", id), c("debug", id + ".txt"), ...housekeepPort().engineExtraSessionCleanupPaths({ id, home: CFG.home })];
  // 联络簿只用 SID 前八位；保留存在同前缀会话时有歧义的目录。
  if (typeof cwd === "string" && path.isAbsolute(cwd) && validName(id.slice(0, 8))) files.push(path.join(cwd, ".cccodroid", "agents", id.slice(0, 8)), agentsDir(cwd, id));
  return files;
}
function cleanupPathOk(file, meta) {
  if (typeof file !== "string" || !path.isAbsolute(file) || path.normalize(file) !== file) return false;
  const { id } = meta;
  const tmp = path.relative(claudeTmpRoot(), file).split(path.sep);
  return exactCleanupPaths(meta).includes(file) ||
    (path.dirname(file) === editsDir() && isEditFor(path.basename(file), id)) ||
    (tmp.length === 2 && validName(tmp[0]) && tmp[1] === id);
}
function cleanupFiles(id, meta) {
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
function removeCleanupFile(file, want, strict = false) {
  const st = absent(file);
  if (st && fileId(st) !== want) { if (strict) throw new Error(`Trash file changed: ${path.basename(file)}`); return; }
  if (st) fs.rmSync(file, { recursive: true, force: true });
  const dir = path.dirname(file);
  if (absent(dir)) syncDir(dir);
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
    await fs.promises.rm(brainDir, { recursive: true, force: true }).catch(() => {});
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
      if (fs.statSync(p).mtimeMs < cut) fs.rmSync(p, { force: true });
    }
  } catch (e) { log("回收站清理失败: " + e.message); }
}

/** 导出：manifest.json + sessions/<id>.jsonl + sessions/<id>/…（子代理/rollout 等，流式压缩，gw/bigfile.mjs） */
const freeBytes = (dir) => { try { const s = fs.statfsSync(dir); return s.bavail * s.bsize; } catch { return Infinity; } };
/** 按顺序用 O_EXCL 占位导出文件名，避免同秒并发导出互相覆盖（FIND-030）；写失败时调用方删除占位文件 */
export function reserveExportFile(dir, stamp) {
  const C = fs.constants;
  for (let k = 1; k < 100; k++) {
    const f = path.join(dir, k === 1 ? `sessions-${stamp}.zip` : `sessions-${stamp}-${k}.zip`);
    let fd;
    try { fd = fs.openSync(f, C.O_WRONLY | C.O_CREAT | C.O_EXCL | (C.O_NOFOLLOW || 0), 0o600); }
    catch (e) { if (e.code === "EEXIST") continue; throw e; }
    try { fs.closeSync(fd); } catch {}
    return f;
  }
  return null;
}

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
  } catch (e) { try { fs.rmSync(file, { force: true }); } catch {} throw e; }
  let bytes;
  try {
    bytes = await zipToFile(tmp, entries, fd);
    fs.renameSync(tmp, file);   // 覆盖自己占住的空文件
  } catch (e) {
    try { fs.rmSync(tmp, { force: true }); } catch {}
    try { fs.rmSync(file, { force: true }); } catch {}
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
      try { const now = new Date(); fs.utimesSync(dst, now, now); } catch {}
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
