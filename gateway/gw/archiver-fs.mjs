// ─────────────────────────────────────────────────────────────────────
//  archiver-fs.mjs —— 压缩包条目解析、目录树构造、安全消毒、无软链合并与凭据扫描（L2 层）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import { fileKind } from "./http.mjs";
import { SECRET_NAMES, isSecretName, pathBlocked } from "./files.mjs";
import { moveEntryNoSymlinkRename } from "./comp-relocate.mjs";
import { zipExtract } from "./zipread.mjs";

export const ENTRIES_MAX = 500000;
export const RESERVE = 64 * 1024 ** 2;      // 解压前与解压期留出的余量
export const CREATE_FORMATS = { zip: "zip", "7z": "7z", tar: "tar", "tar.gz": "gzip", "tar.xz": "xz", "tar.bz2": "bzip2" };
/** 不打进压缩包的：凭据目录与凭据文件名（与 files.mjs 的 SECRET_RE / isSecretName 保持一致） */
export const EXCLUDE_DIRS = [".ssh", ".gnupg", ".aws", ".config/gcloud", ".codnexture/shards"];

export const lexists = (x) => { try { fs.lstatSync(x); return true; } catch { return false; } };

/** 7-Zip 的 -slt 列表 → 条目 */
export function parseSlt(text) {
  const out = [];
  const body = text.includes("\n----------\n") ? text.slice(text.indexOf("\n----------\n") + 12) : text;
  for (const block of body.split(/\n\s*\n/)) {
    const kv = {};
    for (const l of block.split("\n")) { const i = l.indexOf(" = "); if (i > 0) kv[l.slice(0, i).trim()] = l.slice(i + 3); }
    if (kv.Path == null) continue;
    const attr = kv.Attributes || "";
    const dir = kv.Folder === "+" || /^D/.test(attr) || / d[rwx-]{9}/.test(attr);
    out.push({ path: kv.Path.replace(/\\/g, "/").replace(/\/+$/, ""), dir, link: / l[rwx-]{9}/.test(attr) || !!kv["Symbolic Link"],
      size: dir ? 0 : Number(kv.Size) || 0, packed: Number(kv["Packed Size"]) || 0,
      mtime: kv.Modified ? Date.parse(kv.Modified.replace(" ", "T").replace(/(\.\d{3})\d+$/, "$1")) || 0 : 0, enc: kv.Encrypted === "+" });
    if (out.length >= ENTRIES_MAX) break;
  }
  return out;
}

export const sltType = (text) => (/^Type = (.+)$/m.exec(text.split("\n----------\n")[0]) || [])[1] || "";

/** 条目路径规整：去掉开头的 / 和 ./，. 段丢掉；有 .. 段的（想跳出解压目录）返回 null */
export function cleanEntry(p) {
  const segs = [];
  for (const s of String(p).replace(/\\/g, "/").split("/")) {
    if (!s || s === ".") continue;
    if (s === "..") return null;
    segs.push(s);
  }
  return segs.join("/");
}

/** 某个目录下的直接子项（目录按条目路径补出来：很多包不单独存目录条目） */
export function childrenOf(list, dir) {
  const pre = dir ? dir + "/" : "", seen = new Map();
  for (const e of list.entries) {
    const p = cleanEntry(e.path);
    if (!p || (pre && !p.startsWith(pre))) continue;
    const rest = p.slice(pre.length);
    if (!rest) continue;
    const i = rest.indexOf("/");
    if (i >= 0) { const n = rest.slice(0, i); const d = seen.get(n); if (!d || !d.dir) seen.set(n, { name: n, dir: true, size: 0, mtime: d?.mtime || 0 }); }
    else if (!seen.has(rest) || !seen.get(rest).dir) seen.set(rest, { name: rest, dir: !!e.dir, link: !!e.link, size: e.size, packed: e.packed, mtime: e.mtime, enc: e.enc, kind: fileKind(rest, e.dir) });
    else if (e.dir) seen.get(rest).mtime = e.mtime;
  }
  const items = [...seen.values()].map((x) => (x.dir ? { ...x, kind: "dir" } : x));
  items.sort((a, b) => (a.dir !== b.dir ? (a.dir ? -1 : 1) : a.name.localeCompare(b.name)));
  return items;
}

/** 选中的条目（文件或目录，路径已规整）展开成要解的文件条目 */
export function pickEntries(list, sel) {
  if (!sel || !sel.length) return list.entries.filter((e) => cleanEntry(e.path) != null);
  const want = sel.map(cleanEntry).filter(Boolean);
  return list.entries.filter((e) => { const p = cleanEntry(e.path); return p != null && want.some((w) => p === w || p.startsWith(w + "/")); });
}

export function checkSpace(dir, need) {
  let free = Infinity;
  try { const s = fs.statfsSync(dir); free = s.bavail * s.bsize; } catch { /* 文件系统不支持 statfs 时放行 */ }
  if (need + RESERVE > free) throw Object.assign(new Error("not enough space"), { status: 507, code: "ENOSPC", need, free });
}

/** 解出来的东西里：指向临时目录外面的软链删掉，特殊文件（FIFO、设备）删掉（异步分批让出事件循环）。
 *  任一目录枚举、条目检查或必要删除失败一律上抛终止（fail-closed），绝不把未消毒目录放进 mergeInto。 */
export async function sanitizeTree(root, { signal } = {}) {
  const checkAbort = () => {
    if (signal?.aborted) throw Object.assign(new Error("cancelled"), { code: "ABORT_ERR" });
  };
  checkAbort();
  const realRoot = await fs.promises.realpath(root);
  let n = 0;
  const walk = async (d) => {
    checkAbort();
    const ds = await fs.promises.readdir(d);
    for (const name of ds) {
      checkAbort();
      if ((++n & 255) === 0) {
        await new Promise((ok) => setImmediate(ok));
        checkAbort();
      }
      const f = path.join(d, name);
      const st = await fs.promises.lstat(f);
      if (st.isSymbolicLink()) {
        let t = null;
        try {
          t = await fs.promises.realpath(f);
        } catch (e) {
          if (e?.code !== "ENOENT" && e?.code !== "ELOOP" && e?.code !== "ENOTDIR" && e?.code !== "EACCES") throw e;
          /* 悬空/循环/不可达软链视作越界目标，必须删除 */
        }
        if (!t || !(t === realRoot || t.startsWith(realRoot + path.sep))) {
          await fs.promises.unlink(f);
        }
      } else if (st.isDirectory()) {
        await walk(f);
      } else if (!st.isFile()) {
        await fs.promises.unlink(f);
      }
    }
  };
  await walk(root);
}

/** 临时目录里的东西挪进 dest：dest 不存在就整个改名过去；存在就用 lstatSync 确认是真实目录（防软链 TOCTOU），
 *  再逐个挪入，同名（含悬空软链）的新来者改成「名字 (2)」（A-03） */
export function mergeInto(stage, dest) {
  if (!lexists(dest)) { fs.renameSync(stage, dest); fs.mkdirSync(stage); return; }
  const dstSt = fs.lstatSync(dest);
  if (dstSt.isSymbolicLink() || !dstSt.isDirectory()) throw new Error("destination is not a folder");
  for (const n of fs.readdirSync(stage)) moveEntryNoSymlinkRename(path.join(stage, n), uniquePath(path.join(dest, n)));
}

export function uniquePath(p) {
  if (!lexists(p)) return p;
  const dir = path.dirname(p), base = path.basename(p);
  // 纯点文件（如 .gitignore）没有扩展名：直接按整名加序号，不要切成 ".gitignore (2).gitignore"
  let stem = base, ext = "";
  if (!(base.startsWith(".") && base.indexOf(".", 1) < 0)) {
    const m = /^(.+?)((?:\.tar)?\.[^.]{1,8})?$/.exec(base);
    stem = (m && m[1]) || base;
    ext = (m && m[2]) || "";
  }
  for (let i = 2; ; i++) { const q = path.join(dir, `${stem} (${i})${ext}`); if (!lexists(q)) return q; }
}

/** 扫描待压缩条目里的敏感文件/凭据目录（统一复用 files.mjs 的 isSecretName / pathBlocked）与逃逸/指向凭据的软链。
 *  /sdcard 不区分大小写且 7zz 打包 zip 默认跟随软链，源树内部目录软链按受深限无环递归排查凭据；
 *  任何目录枚举、条目检查或路径解析失败一律上抛中止打包（fail-closed），超过 maxFiles 抛 413。 */
export async function collectSecretExcludes(items, { maxFiles = 200000, signal } = {}) {
  const out = [];
  let seen = 0;
  const checkAbort = () => {
    if (signal?.aborted) throw Object.assign(new Error("cancelled"), { code: "ABORT_ERR" });
  };
  const bump = () => {
    checkAbort();
    if (++seen > maxFiles) {
      throw Object.assign(new Error("too many files to scan for secrets"), { status: 413, code: "TOO_MANY_FILES" });
    }
  };
  const walk = async (abs, rel, realRoot, ancestors, linkDepth) => {
    bump();
    if ((seen & 255) === 0) {
      await new Promise((ok) => setImmediate(ok));
      checkAbort();
    }
    const st = await fs.promises.lstat(abs);
    const base = path.basename(abs);
    if (st.isSymbolicLink()) {
      let target = null;
      try {
        target = await fs.promises.realpath(abs);
      } catch (e) {
        if (e?.code !== "ENOENT" && e?.code !== "ELOOP" && e?.code !== "ENOTDIR" && e?.code !== "EACCES") throw e;
        /* 悬空/循环/不可达软链视作越界排除 */
      }
      const outside = !target || !realRoot || (target !== realRoot && !target.startsWith(realRoot + path.sep));
      const targetBase = target ? path.basename(target) : "";
      if (outside || isSecretName(base) || isSecretName(targetBase) || pathBlocked(abs) || pathBlocked(target)) {
        out.push(rel);
        return;
      }
      // 指向源树内部的目录软链：7zz 打包 zip 会跟随软链，必须做无环受深限递归排查其中的凭据
      const tst = await fs.promises.stat(target);
      if (tst.isDirectory()) {
        if (ancestors.has(target) || linkDepth >= 8) { out.push(rel); return; }
        const ds = await fs.promises.readdir(target);
        const nextAnc = new Set(ancestors);
        nextAnc.add(target);
        for (const n of ds) {
          await walk(path.join(target, n), rel + "/" + n, realRoot, nextAnc, linkDepth + 1);
        }
      }
      return;
    }
    if (isSecretName(base) || pathBlocked(abs)) { out.push(rel); return; }
    if (!st.isDirectory()) return;
    const realDir = await fs.promises.realpath(abs);
    if (pathBlocked(realDir)) { out.push(rel); return; }
    const nextAnc = new Set(ancestors);
    nextAnc.add(realDir);
    const ds = await fs.promises.readdir(abs);
    for (const n of ds) {
      await walk(path.join(abs, n), rel + "/" + n, realRoot, nextAnc, linkDepth);
    }
  };
  for (const f of items) {
    checkAbort();
    const realRoot = await fs.promises.realpath(f);
    await walk(f, path.basename(f), realRoot, new Set([realRoot]), 0);
  }
  return out;
}

export const PREV_DIR = () => path.join(CFG.workspace, ".cache", "archive-preview");
const PREV_KEEP = 24;

export function prunePreview() {
  let ds = [];
  try { ds = fs.readdirSync(PREV_DIR()).map((n) => { const f = path.join(PREV_DIR(), n); try { return { f, t: fs.statSync(f).mtimeMs }; } catch { return null; } }).filter(Boolean); } catch { return; }
  ds.sort((a, b) => b.t - a.t);
  for (const d of ds.slice(PREV_KEEP)) fs.rmSync(d.f, { recursive: true, force: true });
}

export async function extractZipNative(file, items, stage, j) {
  let done = 0;
  j.skipped = 0;
  for (const e of items) {
    if (j.ac.signal.aborted) throw Object.assign(new Error("cancelled"), { code: "ABORT_ERR" });
    const p = cleanEntry(e.path);
    if (!p) { j.skipped++; continue; }
    const out = path.join(stage, p);
    if (e.dir) { fs.mkdirSync(out, { recursive: true }); continue; }
    if (e.link) { j.skipped++; continue; }           // 软链不解（目标可能指到包外；安卓共享存储也不支持软链）
    fs.mkdirSync(path.dirname(out), { recursive: true });
    if (lexists(out)) { j.skipped++; continue; }     // 包里重复的同名条目：留第一个
    await zipExtract(file, e, out, { signal: j.ac.signal, onBytes: (k) => { done += k; j.done = done; j.pct = j.total ? Math.min(99, Math.floor(done * 100 / j.total)) : 0; } });
    try { fs.utimesSync(out, new Date(e.mtime), new Date(e.mtime)); } catch { /* 共享存储不支持修改时间戳时忽略 */ }
  }
}
