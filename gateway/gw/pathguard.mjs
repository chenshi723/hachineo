import fs from "node:fs";
import path from "node:path";
import { CFG, PREFIX } from "./config.mjs";

// ── 应用私有目录的判定：按目录身份（设备号 + inode）比，不按路径字符串比 ──
// 安卓上同一个数据目录有好几个名字：/data/data/<包名> 和 /data/user/0/<包名> 是绑定挂载（不是软链），
// realpath 不会把它们归并，按字符串前缀比，换个写法就绕过去了（0.6.9 审计 P0-1 / P0-2；0.6.9 的网关起不来也是这个根子）。
// 这里逐级往上看「这个路径的每一层上级目录是谁」，碰到工作区就放行，碰到私有根就拒绝 —— 别名、以后再冒出来的别名一并认得。
//
// 私有根：home、运行时（files/）、工具链前缀、整个应用数据目录（shared_prefs、app_webview、databases… 都在里面）。
// 工作区在 home 下面，是唯一的豁免；工作区若就是 home（或它的上级），豁免作废。

const ALIAS_RE = /^\/data\/(?:data|user(?:_de)?\/\d+)\/([^/]+)$/;

/** 应用数据目录（/data/user/0/<包名>）及它的别名。外壳交 CCAPP_DATA_DIR；老外壳没交时按运行时目录（files/）的上一级推 */
export function dataRoots() {
  const out = new Set();
  let d = process.env.CCAPP_DATA_DIR || (PREFIX && process.env.CCAPP_RUNTIME ? path.dirname(process.env.CCAPP_RUNTIME) : "");
  if (!d) return [];
  try { d = fs.realpathSync(d); } catch { /* 根目录尚未创建时保留原始路径加入候选集合 */ }
  out.add(d);
  const m = ALIAS_RE.exec(d);
  if (m) {
    const user = (/^\/data\/user(?:_de)?\/(\d+)\//.exec(d + "/") || [])[1] || "0";
    out.add(`/data/user/${user}/${m[1]}`); out.add(`/data/user_de/${user}/${m[1]}`);
    if (user === "0") out.add(`/data/data/${m[1]}`);
  }
  return [...out];
}

/** 所有私有根（字符串形式；判定按身份，这里只是候选） */
export function privateRoots() {
  return [CFG.home, CFG.runtime, PREFIX, ...dataRoots()].filter(Boolean);
}

const realpathNative = (p) => (typeof fs.realpathSync.native === "function" ? fs.realpathSync.native(p) : fs.realpathSync(p));
const idOf = (p) => { try { const s = fs.statSync(p); return s.dev + ":" + s.ino; } catch { return null; } };
const lstatIdOf = (p) => { try { const s = fs.lstatSync(p); return s.dev + ":" + s.ino; } catch { return null; } };
const idSet = (list) => new Set(list.map(idOf).filter(Boolean));

/** 一个路径和它所有上级目录（从深到浅），到 / 为止 */
function* ancestors(p) {
  let cur = path.resolve(p);
  for (;;) { yield cur; const up = path.dirname(cur); if (up === cur) return; cur = up; }
}

/** 按 Linux 内核 path_lookupat 语义逐段解析软链再处理 `..`（含不存在尾部与悬空软链，Z3-P1-4 + Dangling P3）：
 *  JS 版 fs.realpathSync / path.resolve 会先字面折叠 `sym/..`，与内核先解软链再走 `..` 分叉。 */
function resolveKernelPath(rawPath) {
  const s = String(rawPath || "");
  if (!s) return { path: "", loop: false };
  try {
    return { path: realpathNative(s), loop: false };
  } catch { /* 目标尚未落盘或包含断链，转为逐级向上解析父目录 */ }
  const start = path.isAbsolute(s) ? s : path.join(process.cwd(), s);
  const segs = start.split("/").filter((x) => x && x !== ".");
  let cur = "/";
  let hops = 0;
  let i = 0;
  let nonexistentTail = false;
  while (i < segs.length) {
    const seg = segs[i++];
    if (seg === "..") {
      cur = path.dirname(cur);
      continue;
    }
    const next = cur === "/" ? "/" + seg : cur + "/" + seg;
    if (!nonexistentTail) {
      let lst = null;
      try { lst = fs.lstatSync(next); } catch { nonexistentTail = true; }
      if (lst && lst.isSymbolicLink()) {
        if (++hops > 40) return { path: next, loop: true };
        let target = "";
        try { target = fs.readlinkSync(next); } catch { return { path: next, loop: true }; }
        const tSegs = target.split("/").filter((x) => x && x !== ".");
        if (path.isAbsolute(target)) cur = "/";
        segs.splice(i, 0, ...tSegs);
        continue;
      }
    }
    cur = next;
  }
  return { path: cur, loop: false };
}

/** 工作区豁免还算不算数：工作区本身是私有根、或者装着某个私有根（比如工作区设成了 home 的上级）就不算 */
function workspaceIds(priv) {
  const ws = idOf(CFG.workspace);
  if (!ws || priv.has(ws)) return new Set();
  if (holdsPrivate(CFG.workspace, { workspace: false })) return new Set();
  return new Set([ws]);
}

/** 这个路径（按 Linux 内核语义先解软链再走 `..`，并核验字面祖先链）落在哪：
 *  "workspace" 工作区里；"private" 应用私有目录里（工作区除外）；"public" 都不是 */
export function zoneOf(p) {
  const priv = idSet(privateRoots());
  const ws = workspaceIds(priv);
  const wsLinkId = lstatIdOf(CFG.workspace);
  const kr = resolveKernelPath(p);
  if (kr.loop) return "private";

  const checkResolved = (target) => {
    let anchor = null;
    for (const a of ancestors(target)) {
      if (idOf(a)) { anchor = a; break; }
    }
    if (!anchor) return "public";
    let realAnchor = anchor;
    try { realAnchor = realpathNative(anchor); } catch { /* 锚点路径无法解析时回退原值参与祖先匹配 */ }
    for (const a of ancestors(realAnchor)) {
      const id = idOf(a);
      if (!id) continue;
      if (ws.has(id)) return "workspace";
      if (priv.has(id)) return "private";
    }
    return "public";
  };

  // 字面祖先检查（CE-2 纵深加固 + 软链工作区豁免）：
  // 私有目录内任意指向 workspace 的软链必须判 "private"；但若 CFG.workspace 自身就是 home 内的软链，
  // 通过 lstat dev:ino 识别其为 CFG.workspace 本体并予以豁免（兼容 Android 绑定挂载别名）。
  const checkLexical = (rawTarget) => {
    const start = path.resolve(rawTarget);
    for (const a of ancestors(start)) {
      let lst = null;
      try { lst = fs.lstatSync(a); } catch { continue; }
      if (lst.isSymbolicLink()) {
        const lid = lst.dev + ":" + lst.ino;
        if (wsLinkId && lid === wsLinkId) {
          const id = idOf(a);
          if (id && ws.has(id)) return "workspace";
        }
        // 非 CFG.workspace 本体的软链不授予工作区豁免，继续向父目录核查是否位于私有目录内
        continue;
      }
      const id = lst.dev + ":" + lst.ino;
      if (ws.has(id)) return "workspace";
      if (priv.has(id)) return "private";
    }
    return "public";
  };

  const z = checkResolved(kr.path);
  if (z === "private") return "private";
  const zLex = checkLexical(p);
  if (zLex === "private") return "private";
  return z;
}

/** 共享存储根及标准一级系统目录（/sdcard、/storage/emulated/0、/sdcard/DCIM 等）：禁止整目录删除 */
const SHARED_ROOT_RE = /^\/(?:sdcard|storage(?:\/(?:emulated(?:\/\d+)?|self(?:\/primary)?|[0-9a-f]{4}-[0-9a-f]{4}))?)$/i;
const SHARED_TOP_SYS_RE = /^\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary|[0-9a-f]{4}-[0-9a-f]{4}))\/(?:android|dcim|pictures|download|downloads|documents|movies|music|podcasts|alarms|notifications|ringtones|audiobooks)$/i;
const SYS_TOP_RE = /^\/(?:|bin|boot|data|dev|etc|lib|lib64|mnt|odm|oem|proc|product|root|sbin|sys|system|system_ext|vendor)$/;

/** 绝不允许整目录删除的受保护根目录（files.mjs 与 projects.mjs 共用单一真相，P1-22） */
export function isProtectedRoot(dir, { allowCustomSharedSubdir = false } = {}) {
  if (!dir || typeof dir !== "string") return true;
  const kr = resolveKernelPath(dir);
  if (kr.loop) return true;
  const r = kr.path || path.resolve(dir);
  const raw = path.resolve(dir);
  for (const cand of (r === raw ? [r] : [r, raw])) {
    if (SYS_TOP_RE.test(cand)) return true;
    if (SHARED_ROOT_RE.test(cand)) return true;
    if (SHARED_TOP_SYS_RE.test(cand)) return true;
    if (!allowCustomSharedSubdir) {
      if (cand.split("/").length < 4) return true;
      if (/^\/storage\/(emulated\/\d+|[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|self\/primary)(\/[^/]+)?$/i.test(cand)) return true;
      if (/^\/sdcard(\/[^/]+)?$/i.test(cand)) return true;
    }
  }
  if (holdsPrivate(dir) || isPrivate(dir) || holdsPrivate(r) || isPrivate(r) || holdsPrivate(raw) || isPrivate(raw)) return true;
  return false;
}

/** 在应用私有目录里（工作区除外） */
export const isPrivate = (p) => zoneOf(p) === "private";

/** dir 是某个私有根（或工作区）本身或它的上级：这种目录不能整个删、不能当项目、不能整个压缩或当附加目录。
 *  按身份比，别名也认得 */
export function holdsPrivate(dir, { workspace = true } = {}) {
  const want = idOf(dir);
  if (!want) return false;
  const roots = [...privateRoots(), ...(workspace ? [CFG.workspace] : [])];
  for (const r of roots) {
    const raw = path.resolve(r);
    const kr = resolveKernelPath(raw);
    const real = kr.path || raw;
    for (const cand of (real === raw ? [raw] : [raw, real])) {
      for (const a of ancestors(cand)) if (idOf(a) === want) return true;
    }
  }
  return false;
}

/** 两个路径是不是同一个目录 / 文件（别名也认） */
export const sameFile = (a, b) => { const x = idOf(a); return !!x && x === idOf(b); };

/** 是否为 Antigravity 产物目录（~/.gemini/antigravity-cli/brain/<conv-id>/...）内的普通非内部产物路径。
 *  仅用于只读文件查看（GET /api/file 与 /api/file/stat），绝不用于写入、删除或列目录。 */
export function isBrainArtifact(real) {
  if (!real || typeof real !== "string") return false;
  const brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain");
  let st;
  // .gemini / antigravity-cli / brain 每一级都得是真目录：任一级是软链就可能把别处接进来（P3-6）
  for (const d of [path.join(CFG.home, ".gemini"), path.join(CFG.home, ".gemini", "antigravity-cli"), brainDir]) {
    try { st = fs.lstatSync(d); } catch { return false; }
    if (!st.isDirectory()) return false;
  }
  const brainId = idOf(brainDir);
  if (!brainId) return false;
  // 按内核真实路径核验归属，阻止 sym/.. 逃逸到私有目录（Z3-P1-4）
  let rawLst;
  try { rawLst = fs.lstatSync(real); } catch { return false; }
  if (rawLst.isSymbolicLink() || rawLst.isDirectory() || !rawLst.isFile() || rawLst.nlink > 1) return false;
  let kReal;
  try { kReal = realpathNative(real); } catch { return false; }
  let cur = kReal;
  const segs = [];
  let matched = false;
  for (;;) {
    const up = path.dirname(cur);
    if (up === cur) break;
    segs.push(path.basename(cur));
    cur = up;
    if (idOf(cur) === brainId) { matched = true; break; }
  }
  if (!matched || segs.length < 2) return false;
  segs.reverse();
  for (const seg of segs) {
    if (!seg || seg === "." || seg === "..") return false;
  }
  if (segs[0].startsWith(".")) return false;
  for (let i = 1; i < segs.length; i++) {
    if (segs[i].startsWith(".") && !(segs[i] === ".user_uploaded" && i < segs.length - 1)) {
      return false;
    }
  }
  // 逐级 lstat 核验 brain/ 下无软链，且目标为单硬链普通文件（PathGuard P3）
  let step = brainDir;
  for (let i = 0; i < segs.length; i++) {
    step = path.join(step, segs[i]);
    let lst;
    try { lst = fs.lstatSync(step); } catch { return false; }
    if (lst.isSymbolicLink()) return false;
    if (i === segs.length - 1) {
      if (lst.isDirectory() || !lst.isFile() || lst.nlink > 1) return false;
      if (lst.dev !== rawLst.dev || lst.ino !== rawLst.ino) return false;
    }
  }
  return true;
}

/** 是否为网关导出目录（~/.exports → CFG.home/exports）内的普通导出产物（会话 ZIP / 用量 CSV / 月报 PNG）。
 *  仅用于只读文件查看与流式 SAF 另存为（GET /api/file 与 /api/file/stat），绝不放行 exports/shared、隐藏段、软链、硬链（nlink > 1）或写/删/列目录。 */
export function isExportArtifact(real) {
  if (!real || typeof real !== "string") return false;
  const exportsDir = path.join(CFG.home, "exports");
  let st;
  for (const d of [CFG.home, exportsDir]) {
    try { st = fs.lstatSync(d); } catch { return false; }
    if (!st.isDirectory()) return false;
  }
  const exportsId = idOf(exportsDir);
  if (!exportsId) return false;
  let rawLst;
  try { rawLst = fs.lstatSync(real); } catch { return false; }
  if (rawLst.isSymbolicLink() || rawLst.isDirectory() || !rawLst.isFile() || rawLst.nlink > 1) return false;
  let kReal;
  try { kReal = realpathNative(real); } catch { return false; }
  let cur = kReal;
  const segs = [];
  let matched = false;
  for (;;) {
    const up = path.dirname(cur);
    if (up === cur) break;
    segs.push(path.basename(cur));
    cur = up;
    if (idOf(cur) === exportsId) { matched = true; break; }
  }
  if (!matched || segs.length < 1) return false;
  segs.reverse();
  if (segs[0] === "shared") return false;
  let step = exportsDir;
  for (let i = 0; i < segs.length; i++) {
    const seg = segs[i];
    if (!seg || seg === "." || seg === ".." || seg.startsWith(".")) return false;
    step = path.join(step, seg);
    let lst;
    try { lst = fs.lstatSync(step); } catch { return false; }
    if (lst.isSymbolicLink()) return false;
    if (i === segs.length - 1) {
      if (lst.isDirectory() || !lst.isFile() || lst.nlink > 1) return false;
      if (lst.dev !== rawLst.dev || lst.ino !== rawLst.ino) return false;
    }
  }
  return true;
}
