// ── 会话元数据唯一所有者（NAMES / PINS / MISC / PEEK_CACHE / KIND_CACHE / 定位与列表） ──
// 方向：sessions.mjs（HTTP 路由与搜索）→ sessionops.mjs（回收/删消息/导入导出事务）→ session-meta.mjs（本模块）。
// 所有跨模块会话元数据写回滚、缓存失效与文件定位统一收口在此，杜绝事务层反引 HTTP 门面。
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, SID_RE, log } from "./config.mjs";
import { projectSlug } from "./project-dir.mjs";
import { isObj, loadState, saveState } from "./statefile.mjs";
import { isInjected } from "./integrity.mjs";
import { looksBackground } from "./sessmanaged.mjs";
import { runList } from "./runs.mjs";

// ── 会话重命名表 / 置顶表 / 杂项表 ────────────────────────────────────
// 文件坏了（解析不了、或是 null / 数组之类）：留底成 .bad-* 再当没有，别让整个会话列表跟着抛错（#98 03-012）
const namesShape = (j) => {
  if (!isObj(j)) return undefined;
  const out = {};
  for (const [id, v] of Object.entries(j)) if (typeof v === "string" && v) out[id] = v;
  return out;
};
export let NAMES = loadState(PATHS.names, { shape: namesShape, fallback: () => ({}) }).data;

// 会话标题只在这里定：用户改名 / 自动起名 > 第一句提问。列表、详情、搜索都走它，免得顶栏和侧栏各说各的（#44）
export const sessionTitle = (id, meta) => NAMES[id] || meta.title;

export function saveNames() {
  const ok = saveState(PATHS.names, NAMES);
  if (!ok) log("会话标题没保存上（存储满了或没有权限）");
  return ok;
}

// 置顶表：会话号 → 置顶时刻
const PINS_FILE = path.join(CFG.home, "ccapp-session-pins.json");
const pinsShape = (j) => {
  if (!isObj(j)) return undefined;
  const out = {};
  for (const [id, v] of Object.entries(j)) if (Number.isFinite(+v)) out[id] = +v;
  return out;
};
// PINS 以前坏了不留下底，下一次保存就把用户置顶全盖掉（197-9.8）
export let PINS = loadState(PINS_FILE, { shape: pinsShape, fallback: () => ({}) }).data;

export function savePins() {
  const ok = saveState(PINS_FILE, PINS);
  if (!ok) log("会话置顶没保存上（存储满了或没有权限）");
  return ok;
}

// 杂项表：会话号 → true/false（用户在菜单里显式归入或移出杂项，优先级高于自动识别）
const MISC_FILE = path.join(CFG.home, "ccapp-session-misc.json");
const miscShape = (j) => {
  if (!isObj(j)) return undefined;
  const out = {};
  for (const [id, v] of Object.entries(j)) if (typeof v === "boolean") out[id] = v;
  return out;
};
export let MISC = loadState(MISC_FILE, { shape: miscShape, fallback: () => ({}) }).data;

export function saveMisc() {
  const ok = saveState(MISC_FILE, MISC);
  if (!ok) log("会话杂项没保存上（存储满了或没有权限）");
  return ok;
}

/** 单写者原子改表 + 失败精确回滚：写盘失败时恢复原属性描述符（含原本不存在的删除态）。 */
function updateMetaEntry(table, save, id, value, { skipUnchanged = true } = {}) {
  const before = Object.getOwnPropertyDescriptor(table, id);
  if (skipUnchanged && before?.value === value) return true;
  if (value === undefined) delete table[id];
  else table[id] = value;
  if (save()) return true;
  if (before) Object.defineProperty(table, id, before);
  else delete table[id];
  return false;
}

export function setSessionName(id, title, opts) {
  return updateMetaEntry(NAMES, saveNames, id, title, opts);
}

export function clearSessionName(id) {
  return updateMetaEntry(NAMES, saveNames, id, undefined, { skipUnchanged: true });
}

export function setSessionPin(id, pinned, opts) {
  return updateMetaEntry(PINS, savePins, id, pinned, opts);
}

export function clearSessionPin(id) {
  return updateMetaEntry(PINS, savePins, id, undefined, { skipUnchanged: true });
}

export function setSessionMisc(id, misc, opts) {
  return updateMetaEntry(MISC, saveMisc, id, misc, opts);
}

export function forgetMisc(id) {
  return updateMetaEntry(MISC, saveMisc, id, undefined, { skipUnchanged: true });
}

/** 回收/回滚清理该会话的置顶与重命名表：两表都尝试落盘，任一失败即返回 false（且失败项回滚原值）。 */
export function clearSessionMeta(id) {
  const pinOk = clearSessionPin(id);
  const nameOk = clearSessionName(id);
  return pinOk && nameOk;
}

/** 从回收站恢复元数据：先恢复改名再恢复置顶，任一写盘失败立即返回 false。 */
export function restoreSessionMeta({ id, title, renamed, pinned }) {
  if (renamed && title && !setSessionName(id, title)) return false;
  if (pinned && !setSessionPin(id, pinned)) return false;
  return true;
}

/** 导入会话时补写标题：只补不覆盖（本地已有用户标题不动，由调用方统一 saveNames）。 */
export function absorbImportedTitle(id, title) {
  if (title && !NAMES[id]) NAMES[id] = String(title).slice(0, 120);
}

/** 列表共用：用户在菜单里显式归入/移出杂项，覆盖自动识别；改过名或置顶过的不自动归。 */
export function sessionMisc(id, meta) {
  if (Object.hasOwn(MISC, id)) return !!MISC[id];
  if (NAMES[id] || PINS[id]) return false;
  return !!meta && looksBackground(id, meta.created, meta.entrypoint);
}

// ── 会话缓存、定位与列表 ──────────────────────────────────────────────
/** 项目目录名 → 真实 cwd（从 jsonl 里读，目录名本身不可逆） */
export const PEEK_CACHE = new Map();   // 标题/cwd 取自文件开头，写进去就不变了，没必要每次列表都重读

export function invalidatePeekCache(file) {
  if (file) PEEK_CACHE.delete(file);
}

// Claude Code 自己的 /resume 只滤 sessionKind=daemon / daemon-worker（后台守护进程开的会话，不是用户
// 开的那条对话）；bg 是用户自己甩到后台的会话，在 /resume 里带「bg」标记照常显示，这里不能一起藏掉。
// 同样不按 isSidechain / 标题猜：用户从工具调用里接出来的会话、被复用成任务的会话都不能因此消失。
const HIDDEN_KINDS = new Set(["daemon", "daemon-worker"]);
const KIND_MAX = 5000;
let KIND_CACHE = new Map();   // 上一轮的热记录；读完整轮再换表，避免未命中逐个挤走后面还要读的记录

function sessionKindRecord({ file, size, mtime, ino }) {
  const hit = KIND_CACHE.get(file);
  if (hit && hit.size === size && hit.mtime === mtime && hit.ino === ino) return hit;
  let kind = "", fd = null;
  try {
    fd = fs.openSync(file, "r");
    // 和 Claude Code 读 /resume 元数据一样：只看文件开头 64 KB 里第一条带 parentUuid 的记录。sessionKind
    // 就在这条记录上；不整份读，免得几千个会话时列表被磁盘拖住。找不到就当普通会话（宁可多显示，不误藏）。
    const buf = Buffer.alloc(65536);
    const n = fs.readSync(fd, buf, 0, buf.length, 0);
    const head = buf.toString("utf8", 0, n);
    for (const line of head.split("\n")) {
      if (!line.trim()) continue;
      let ev;
      try { ev = JSON.parse(line); } catch {
        // 这一行被 64 KB 截断 / 不是完整 JSON：只有它看起来就是主记录时才停，其余（如超长正文）继续往下找。
        // 解析不了就当普通会话显示——宁可多显示，也不能把用户自己的对话藏掉。
        if (line.includes('"parentUuid":')) break;
        continue;
      }
      if (!ev || !Object.prototype.hasOwnProperty.call(ev, "parentUuid")) continue;
      if (typeof ev.sessionKind === "string") kind = ev.sessionKind;
      break;
    }
  } catch { return null; } finally {
    if (fd != null) try { fs.closeSync(fd); } catch { /* 关闭只读句柄失败时忽略，避免掩盖主流程 */ }
  }
  return { size, mtime, ino, kind };
}

// ── 附件路径标题去噪与最近消息摘要（零额外依赖） ──────────────────────
const IMG_EXT_RE = /\.(?:png|jpe?g|webp|gif|bmp|heic|heif|avif|svg|ico)$/i;
const VID_EXT_RE = /\.(?:mp4|mov|mkv|webm|avi|m4v|3gp)$/i;
const AUD_EXT_RE = /\.(?:mp3|wav|m4a|aac|ogg|opus|flac)$/i;
const UPLOAD_STAMP_RE = /^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})-(.+)$/;
const GENERIC_MEDIA_STEM_RE = /^(?:img|vid|pxl|dsc|screenshot|screenrecording|screen_recording|photo|image|video|audio|recording|mmexport|wx_camera|file|clip|capture|tmp|temp|attachment|upload|media)[_\-\s0-9a-f]*$|^[0-9a-f\-]{8,}$/i;
const SINGLE_PATH_WITH_EXT_RE = /^@(\/[^\r\n@]+\.[A-Za-z0-9]{1,8})$/;
const INLINE_ATTACH_RE = /(?:^|(?<=\s))@(\/[^\s]+)/g;

function stripUploadStamp(name) {
  const m = UPLOAD_STAMP_RE.exec(name);
  if (!m) return name;
  const mo = +m[2], da = +m[3], hh = +m[4], mi = +m[5], ss = +m[6], rest = m[7];
  if (mo < 1 || mo > 12 || da < 1 || da > 31 || hh > 23 || mi > 59 || ss > 59) return name;
  if (!rest || !rest.trim() || rest === "." || rest === ".." || rest.startsWith(".")) return name;
  return rest;
}

function classifyAttachPath(p) {
  const trimmed = String(p || "").replace(/[\\/]+$/, "");
  const slash = Math.max(trimmed.lastIndexOf("/"), trimmed.lastIndexOf("\\"));
  const rawBase = slash >= 0 ? trimmed.slice(slash + 1) : trimmed;
  const base = stripUploadStamp(rawBase);
  const kind = IMG_EXT_RE.test(base) ? "image" : VID_EXT_RE.test(base) ? "video" : AUD_EXT_RE.test(base) ? "audio" : "file";
  const dot = base.lastIndexOf(".");
  const stem = dot > 0 ? base.slice(0, dot) : base;
  const generic = !base || GENERIC_MEDIA_STEM_RE.test(stem);
  return { base, kind, generic };
}

function parseAttachText(raw) {
  const s = String(raw || "").trim();
  if (!s.includes("@/")) return { attaches: [], rest: s };
  const single = SINGLE_PATH_WITH_EXT_RE.exec(s);
  if (single) return { attaches: [classifyAttachPath(single[1])], rest: "" };
  const attaches = [];
  const rest = s.replace(INLINE_ATTACH_RE, (_, p) => {
    attaches.push(classifyAttachPath(p));
    return " ";
  }).replace(/\s+/g, " ").trim();
  return { attaches, rest };
}

function attachKindsSummary(attaches) {
  if (!attaches.length) return "";
  const seen = new Set(), labels = [];
  const map = { image: "图片", video: "视频", audio: "音频", file: "文件" };
  for (const a of attaches) {
    if (!seen.has(a.kind)) { seen.add(a.kind); labels.push(map[a.kind]); }
  }
  return labels.join(" · ");
}

export function extractAttachmentSummary(raw) {
  const { attaches } = parseAttachText(raw);
  return attachKindsSummary(attaches);
}

export function denoiseAttachmentTitle(raw) {
  const flat = String(raw || "").replace(/\s+/g, " ").trim();
  if (!flat) return "";
  if (!flat.includes("@/")) return flat.slice(0, 90);
  const { attaches, rest } = parseAttachText(flat);
  if (!attaches.length) return flat.slice(0, 90);
  if (rest) return rest.slice(0, 90);
  if (attaches.length === 1) {
    const a = attaches[0];
    if (!a.generic && a.base) return a.base.slice(0, 90);
    const singleMap = { image: "图片附件", video: "视频附件", audio: "音频附件", file: "文件附件" };
    return singleMap[a.kind] || "文件附件";
  }
  const kinds = attachKindsSummary(attaches);
  return kinds ? (kinds.includes("·") ? kinds : `${kinds}附件`) : "文件附件";
}

/** st：调用方已经 stat 过就传进来。缓存带上 size/mtime/inode：同尺寸原地改写、删消息重写也能察觉（200-15-08） */
export function peekSession(file, st = null) {
  let cur = st;
  if (!cur) { try { cur = fs.statSync(file); } catch { cur = null; } }
  const hit = PEEK_CACHE.get(file);
  if (hit && cur && hit.size === cur.size && hit.mtimeMs === cur.mtimeMs && (hit.ino == null || cur.ino == null || hit.ino === cur.ino)) return hit;
  const rec = peekSessionRaw(file);
  if (cur) { rec.size = cur.size; rec.mtimeMs = cur.mtimeMs; rec.ino = cur.ino; }
  PEEK_CACHE.set(file, rec);
  if (PEEK_CACHE.size > 5000) PEEK_CACHE.delete(PEEK_CACHE.keys().next().value);   // 只增不减（200-6-05）
  return rec;
}

function peekSessionRaw(file) {
  let title = "", cwd = "", firstMsg = "", created = 0, entrypoint = "";
  let fd = null;
  try {
    fd = fs.openSync(file, "r");
    const buf = Buffer.alloc(196608);
    const n = fs.readSync(fd, buf, 0, buf.length, 0);
    for (const line of buf.toString("utf8", 0, n).split("\n")) {
      if (!line.trim()) continue;
      let ev; try { ev = JSON.parse(line); } catch { continue; }
      if (ev.cwd && !cwd) cwd = ev.cwd;
      if (!entrypoint && typeof ev.entrypoint === "string") entrypoint = ev.entrypoint;
      if (!created && ev.timestamp) created = Date.parse(ev.timestamp) || 0;
      if (ev.type === "attachment") continue;

      let text = "";
      const c = ev.message?.content;
      if (typeof c === "string") text = c;
      else if (Array.isArray(c)) {
        const t = c.find((x) => x && x.type === "text");
        if (t) text = t.text;
      }
      if (!text && typeof ev.content === "string" && ev.type === "queue-operation") text = ev.content;

      if (text && ev.type === "user" && !isInjected(text)) { firstMsg = text; break; }
      if (text && !firstMsg && !isInjected(text)) firstMsg = text;
    }
  } catch { /* 读取或路径异常时降级为空元数据，避免打断会话列表 */ } finally {
    // read 抛错（比如路径是目录 → EISDIR）时也要关 fd；以前关闭在 try 里，列表每刷一次漏一个
    if (fd != null) try { fs.closeSync(fd); } catch { /* 关闭句柄失败时忽略，避免掩盖主流程 */ }
  }
  title = denoiseAttachmentTitle(firstMsg);
  return { title: title || "(无标题)", cwd, created, entrypoint };
}

/** 解析工作区真实路径（/sdcard → /storage/emulated/0），确保与 CLI 项目目录编码一致 */
export function realWorkspace() {
  try { return fs.realpathSync(CFG.workspace); } catch { return CFG.workspace; }
}

export function listSessions(limit = 150) {
  const found = [];
  let dirs = [];
  try {
    dirs = fs.readdirSync(PATHS.projects, { withFileTypes: true }).filter((d) => d.isDirectory());
  } catch (e) {
    // 目录还不存在是正常的（刚装、还没跑过会话）；读不了（权限、IO 错误）不能当成空表（FIND-015）
    if (e.code === "ENOENT") dirs = [];
    else {
      const out = [];
      out.error = e.code || e.message || "read_failed";
      out.total = 0;
      return out;
    }
  }

  for (const d of dirs) {
    const dir = path.join(PATHS.projects, d.name);
    let files = [];
    // 只认普通文件：以 .jsonl 结尾的目录以前会被当成会话，peek 每次读它都漏一个 fd，最终 EMFILE
    try { files = fs.readdirSync(dir, { withFileTypes: true }).filter((d) => d.isFile() && d.name.endsWith(".jsonl")).map((d) => d.name); } catch { continue; }
    for (const f of files) {
      const full = path.join(dir, f);
      let st;
      try { st = fs.statSync(full); } catch { continue; }
      found.push({
        id: f.replace(/\.jsonl$/, ""),
        file: full,
        project: d.name,
        mtime: st.mtimeMs,
        size: st.size,
        ino: st.ino,
      });
    }
  }

  // 最近的保留给下次，扫描时不要截断：仍须核对所有守护进程会话、置顶和总数。
  found.sort((a, b) => b.mtime - a.mtime);
  const next = new Map(), visible = [];
  for (const s of found) {
    const rec = sessionKindRecord(s);
    if (rec && next.size < KIND_MAX) next.set(s.file, rec);
    if (!HIDDEN_KINDS.has(rec?.kind)) visible.push(s);
  }
  KIND_CACHE = next;
  const wsReal = realWorkspace();
  const shown = visible.filter((s, i) => i < limit || PINS[s.id]);
  const out = shown.map((s) => {
    const meta = peekSession(s.file, { size: s.size, mtimeMs: s.mtime, ino: s.ino });
    return {
      id: s.id,
      misc: sessionMisc(s.id, meta),
      created: meta.created || 0,
      pinned: PINS[s.id] || 0,
      title: sessionTitle(s.id, meta),
      renamed: !!NAMES[s.id],
      cwd: meta.cwd,
      mtime: Math.floor(s.mtime),
      sizeKb: Math.round(s.size / 1024),
      currentProject: meta.cwd === CFG.workspace || meta.cwd === wsReal,
    };
  });
  const seenIds = new Set(found.map((s) => s.id));
  const liveExtra = [];
  for (const r of runList()) {
    if (!r || r.ended || !r.sessionId || seenIds.has(r.sessionId)) continue;
    seenIds.add(r.sessionId);
    const cwd = r.cwd || CFG.workspace;
    const ts = r.startedAt || Date.now();
    const fallbackTitle = denoiseAttachmentTitle(r.text) || "(无标题)";
    liveExtra.push({
      id: r.sessionId,
      misc: false,
      created: ts,
      pinned: PINS[r.sessionId] || 0,
      title: NAMES[r.sessionId] || fallbackTitle,
      renamed: !!NAMES[r.sessionId],
      cwd,
      mtime: Math.floor(ts),
      sizeKb: 0,
      currentProject: cwd === CFG.workspace || cwd === wsReal,
    });
  }
  liveExtra.sort((a, b) => b.mtime - a.mtime);
  const merged = liveExtra.length ? [...liveExtra, ...out] : out;
  merged.total = visible.length + liveExtra.length;
  return merged;
}

/** 找会话记录。给了 cwd（这一轮实际在哪跑）就先找 claude 按这个目录会去读的那份：同一个会话号出现在
 *  两个项目目录里（手工拷会话）时，封签核对的和 --resume 读的才是同一份（0.6.9 审计 200-S-07，F8）。没给或那里没有，照旧按目录顺序取第一份 */
export function findSessionFile(id, cwd) {
  if (!SID_RE.test(id)) return null;   // 防目录穿越
  if (cwd && typeof cwd === "string") {
    let real = cwd; try { real = fs.realpathSync(cwd); } catch { /* 工作目录不存在或无权 realpath 时退回原路径 */ }
    for (const name of new Set([projectSlug(real), projectSlug(path.resolve(cwd))])) {
      const full = path.join(PATHS.projects, name, id + ".jsonl");
      if (fs.existsSync(full)) return { file: full, project: name };
    }
  }
  let dirs = [];
  try {
    dirs = fs.readdirSync(PATHS.projects, { withFileTypes: true }).filter((d) => d.isDirectory());
  } catch { return null; }
  for (const d of dirs) {
    const full = path.join(PATHS.projects, d.name, id + ".jsonl");
    if (fs.existsSync(full)) return { file: full, project: d.name };
  }
  return null;
}

/** 检测会话文件在项目目录中的可见状态（present / missing / unreadable）：
 *  与 existsSync 不同，项目子目录权限异常或 IO 报错返回 unreadable，绝不把读错当已删（R3-M01）。 */
export function sessionFilePresence(id) {
  if (typeof id !== "string" || !SID_RE.test(id)) return "missing";
  let dirs;
  try { dirs = fs.readdirSync(PATHS.projects, { withFileTypes: true }); }
  catch { return "unreadable"; }
  let result = "missing";
  for (const dir of dirs) {
    if (!dir.isDirectory()) continue;
    const file = path.join(PATHS.projects, dir.name, id + ".jsonl");
    try {
      const st = fs.statSync(file, { throwIfNoEntry: false });
      if (!st) continue;
      if (!st.isFile()) { result = "unreadable"; continue; }
      fs.accessSync(file, fs.constants.R_OK);
      return "present";
    } catch (e) {
      if (e.code !== "ENOENT") result = "unreadable";
    }
  }
  return result;
}

// ── 彻底删除联动清理同步端口（由组装端 server.mjs 注入书签与会话模型清理回调，切掉 sessionops -> bookmarks/sessmodel 动态回边） ──
let purgeCleanupPort = null;

function makePurgeCleanupPortError(msg, code) {
  const err = new Error(msg);
  err.code = code;
  err.status = 503;
  err.purged = 0;
  return err;
}

/** 同步绑定彻底删除清理端口 `{ forgetBookmarks, forgetSessModel }`；传 null 解绑（隔离测试用）。 */
export function bindPurgeCleanupPort(port) {
  if (port === null) {
    purgeCleanupPort = null;
    return;
  }
  if (!port || typeof port !== "object"
    || typeof port.forgetBookmarks !== "function"
    || typeof port.forgetSessModel !== "function") {
    throw new TypeError("session purge cleanup port requires { forgetBookmarks: Function, forgetSessModel: Function } or null");
  }
  purgeCleanupPort = Object.freeze({
    forgetBookmarks: port.forgetBookmarks,
    forgetSessModel: port.forgetSessModel,
  });
}

export function isPurgeCleanupPortBound() {
  return !!(purgeCleanupPort
    && typeof purgeCleanupPort.forgetBookmarks === "function"
    && typeof purgeCleanupPort.forgetSessModel === "function");
}

export function requirePurgeCleanupPort() {
  if (!isPurgeCleanupPortBound()) {
    throw makePurgeCleanupPortError("session purge cleanup port not bound", "SESSION_PURGE_CLEANUP_UNBOUND");
  }
  return purgeCleanupPort;
}

/** 同步调用单个清理回调并校验非 Promise，保证事务内写失败可见且可重试。 */
export function runSyncPurgeCleanup(name, fn, id) {
  const res = fn(id);
  if (res !== null && (typeof res === "object" || typeof res === "function") && typeof res.then === "function") {
    throw makePurgeCleanupPortError(`session purge cleanup callback "${name}" must be synchronous`, "SESSION_PURGE_CLEANUP_ASYNC");
  }
  return Boolean(res);
}
