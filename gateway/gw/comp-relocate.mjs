// 跨包名前缀迁移（L0 零内部出边）：
//  · 等长短软链架构（10 < ownPkg.length <= 18，如 ha.chi.codnexture -> us/hom，零双斜杠）：
//    二进制（ELF/.so/ZIP/大文件）按路径边界等长改写到 dataDir/us 与 dataDir/hom，软链与 UTF-8 文本直写规范路径（覆盖 /files/usr 与 /files/home）；
//  · 同长包名（如 cc.codroid -> ha.chi.neo）直接等长改写；超长包名（> 18 字节）回落等长 fallbackPkg + 轨道 2 文本/软链迁移。
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";

export const DEFAULT_BINARY_TARGET_PKG = "ha.chi.neo";
const ZIP_EXT = [".jmod", ".jar", ".zip", ".whl", ".egg", ".aar", ".apk"];
const looksLikeZip = (name) => ZIP_EXT.some((e) => name.toLowerCase().endsWith(e));
const SMALL_LIMIT = 4 << 20;   // <= 4 MB 整读原地替换
const TEXT_LIMIT = 8 << 20;    // 轨道 2 文本改写上限
const ZIP_LIMIT = 64 << 20;    // <= 64 MB 进 zip 重建
const CHUNK_SIZE = 2 << 20;    // 大文件按 2 MB 分块原地改写
const OVERLAP = 64;            // 大于最长模式（37B + 边界字节），防跨块漏匹配

const CRC_TABLE = (() => {
  const t = new Int32Array(256);
  for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; t[n] = c; }
  return t;
})();
const crc32 = (buf) => { let c = -1; for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8); return (c ^ -1) >>> 0; };

/** 魅族 Flyme 规避：软链严禁调 rename（含 dst 为软链，防内核 bb_inode_rename 死锁），改用新建→删源或先删 dst 软链。 */
export function moveEntryNoSymlinkRename(src, dst) {
  if (src === dst) return;
  if (fs.lstatSync(src).isSymbolicLink()) {
    const t = fs.readlinkSync(src);
    try { fs.unlinkSync(dst); } catch { /* 目标不存在时忽略 */ }
    fs.symlinkSync(t, dst); fs.unlinkSync(src); return;
  }
  try { if (fs.lstatSync(dst).isSymbolicLink()) fs.unlinkSync(dst); } catch { /* 目标不存在时忽略 */ }
  fs.renameSync(src, dst);
}

export function shortSymlinkNames(ownPkg, srcLen = 10) {
  const L = String(ownPkg || "").length;
  if (L <= srcLen || L > srcLen + 8) return null;
  const uLen = 9 + srcLen - L, hLen = 10 + srcLen - L;
  return { usr: uLen === 1 ? "u" : uLen === 2 ? "us" : "usrlink0".slice(0, uLen), home: hLen === 2 ? "hm" : hLen === 3 ? "hom" : "homelink0".slice(0, hLen) };
}
/** 幂等创建 dataDir 下的等长短软链（us -> files/usr、hom -> files/home），先删后建不调用 rename。 */
export function ensureShortSymlinks(dataDir, ownPkg) {
  const names = shortSymlinkNames(ownPkg);
  if (!dataDir || !names) return false;
  try {
    if (!fs.existsSync(dataDir)) return false;
    for (const [name, target] of [[names.usr, "files/usr"], [names.home, "files/home"]]) {
      const link = path.join(dataDir, name);
      let cur = ""; try { cur = fs.readlinkSync(link); } catch { /* 软链尚不存在时继续创建 */ }
      if (cur === target) continue;
      try { fs.unlinkSync(link); } catch { /* 忽略不存在的旧项 */ }
      fs.symlinkSync(target, link);
    }
    return true;
  } catch { /* 测试目录不可写或无权限时忽略 */ return false; }
}
export function isElfSkipRel(rel) {
  return rel === "glibc/lib/ld-linux-aarch64.so.1" || rel.startsWith("lib/libtermux-exec") || rel.startsWith("lib/libtermux-core") || rel.startsWith("libexec/installed-tests/termux-");
}
function isPathBoundaryByte(b) {
  return b === -1 || b === 0 || b === 0x2f || b === 0x3a || b === 0x20 || b === 0x09 || b === 0x0a || b === 0x0d
    || b === 0x22 || b === 0x27 || b === 0x60 || b === 0x3b || b === 0x2c || b === 0x29 || b === 0x5d || b === 0x7d || b === 0x3e || b === 0x3d;
}
export function makeShortSymlinkPairs(fromPkgs, ownPkg) {
  const dst = String(ownPkg || "");
  if (!dst) return [];
  const pairs = [], pushEq = (a, b) => { if (a.length === b.length && a !== b) pairs.push([Buffer.from(a, "ascii"), Buffer.from(b, "ascii")]); };
  for (const raw of Array.isArray(fromPkgs) ? fromPkgs : [fromPkgs]) {
    const src = String(raw || ""), s = src && src !== dst ? (dst.length === src.length ? { usr: "files/usr", home: "files/home" } : shortSymlinkNames(dst, src.length)) : null;
    if (!s) continue;
    for (const pfx of ["/data/data/", "/data/user/0/"]) {
      pushEq(`${pfx}${src}/files/usr`, `${pfx}${dst}/${s.usr}`); pushEq(`${pfx}${src}/files/home`, `${pfx}${dst}/${s.home}`);
    }
  }
  const s10 = shortSymlinkNames(dst, 10);
  if (s10 && 19 + dst.length <= 37) pushEq(`/data/data/${dst}/files/${"/".repeat(37 - 19 - dst.length)}g`, `/data/data/${dst}/${s10.usr}/glibc`);
  return pairs;
}

export function makePairs(fromPkg, toPkg) {
  if (!fromPkg || !toPkg || fromPkg === toPkg || fromPkg.length !== toPkg.length) return [];
  return [[Buffer.from(`data/data/${fromPkg}/`), Buffer.from(`data/data/${toPkg}/`)], [Buffer.from(`data/user/0/${fromPkg}/`), Buffer.from(`data/user/0/${toPkg}/`)]];
}
export function swapBufInPlace(buf, pairs) {
  let hits = 0;
  for (const [from, to] of pairs) for (let i = buf.indexOf(from); i >= 0; i = buf.indexOf(from, i + from.length)) { to.copy(buf, i); hits++; }
  return hits;
}
export function swapBufBoundaryInPlace(buf, pairs, isEof = true, scanLimit = buf.length) {
  let hits = 0;
  for (const [from, to] of pairs) {
    if (from.length !== to.length || buf.length < from.length) continue;
    for (let i = buf.indexOf(from); i >= 0 && i < scanLimit;) {
      const end = i + from.length;
      if (end > buf.length || (end === buf.length && !isEof)) break;
      const next = end < buf.length ? buf[end] : -1;
      if (isPathBoundaryByte(next)) { to.copy(buf, i); hits++; i = buf.indexOf(from, end); }
      else i = buf.indexOf(from, i + 1);
    }
  }
  return hits;
}
/** 对 dpkg *.list 额外替换行尾/EOF 无尾斜杠的 data/data/<fromPkg> 与 data/user/0/<fromPkg>（P1-08） */
export function swapDpkgListInPlace(buf, fromPkg, toPkg) {
  if (!fromPkg || !toPkg || fromPkg === toPkg || fromPkg.length !== toPkg.length) return 0;
  let hits = 0;
  for (const [from, to] of [[Buffer.from(`data/data/${fromPkg}`), Buffer.from(`data/data/${toPkg}`)], [Buffer.from(`data/user/0/${fromPkg}`), Buffer.from(`data/user/0/${toPkg}`)]]) {
    for (let i = buf.indexOf(from); i >= 0; i = buf.indexOf(from, i + from.length)) {
      const next = i + from.length < buf.length ? buf[i + from.length] : -1;
      if (next === -1 || next === 0x2f || next === 0x0a || next === 0x0d) { to.copy(buf, i); hits++; }
    }
  }
  return hits;
}
function swapBufCopy(buf, pairs, boundary = false) {
  if (!pairs.some(([from]) => buf.indexOf(from) >= 0)) return [buf, 0];
  const out = Buffer.from(buf), hits = boundary ? swapBufBoundaryInPlace(out, pairs, true) : swapBufInPlace(out, pairs);
  return hits > 0 ? [out, hits] : [buf, 0];
}
function swapZipName(buf, pairs, boundary) {
  if (!boundary || !buf.length || buf[0] === 0x2f) return swapBufCopy(buf, pairs, boundary);
  const [out, k] = swapBufCopy(Buffer.concat([Buffer.from("/"), buf]), pairs, true);
  return k > 0 ? [out.subarray(1), k] : [buf, 0];
}
const swapStr = (s, fromPkg, toPkg) =>
  s.split(`data/data/${fromPkg}/`).join(`data/data/${toPkg}/`).split(`data/user/0/${fromPkg}/`).join(`data/user/0/${toPkg}/`);

/** 对 zip 类归档（.jar/.zip/.whl/.jmod/.egg/.aar/.apk）的条目名与内容做等长前缀改写，按中央目录顺序重建 */
export function rewriteZip(buf, pairs, { boundary = false } = {}) {
  const LOC = 0x04034b50, CEN = 0x02014b50, EOCD = 0x06054b50;
  let base = -1, eocd = -1;
  for (const o of [0, 4, 8]) if (o + 4 <= buf.length && buf.readUInt32LE(o) === LOC) { base = o; break; }
  if (base < 0) return [buf, 0];
  for (let i = buf.length - 22; i >= base && i >= buf.length - 65557; i--) if (buf.readUInt32LE(i) === EOCD) { eocd = i; break; }
  if (eocd < 0) return [buf, 0];
  const nent = buf.readUInt16LE(eocd + 10), cdOff = buf.readUInt32LE(eocd + 16) + base;
  if (nent === 0xffff || cdOff === 0xffffffff) return [buf, 0];
  let hits = 0, pos = base, p = cdOff;
  const locals = [], cens = [];
  for (let i = 0; i < nent; i++) {
    if (p + 46 > buf.length || buf.readUInt32LE(p) !== CEN) return [buf, 0];
    const cen = Buffer.from(buf.subarray(p, p + 46));
    const nlen = cen.readUInt16LE(28), elen = cen.readUInt16LE(30), clen = cen.readUInt16LE(32);
    if (p + 46 + nlen + elen + clen > buf.length) return [buf, 0];
    const name = Buffer.from(buf.subarray(p + 46, p + 46 + nlen)), extra = Buffer.from(buf.subarray(p + 46 + nlen, p + 46 + nlen + elen)), comment = Buffer.from(buf.subarray(p + 46 + nlen + elen, p + 46 + nlen + elen + clen));
    const method = cen.readUInt16LE(10), csize = cen.readUInt32LE(20), lo = cen.readUInt32LE(42) + base;
    p += 46 + nlen + elen + clen;
    if (lo + 30 > buf.length || buf.readUInt32LE(lo) !== LOC) return [buf, 0];
    const lnlen = buf.readUInt16LE(lo + 26), lelen = buf.readUInt16LE(lo + 28);
    if (lo + 30 + lnlen + lelen + csize > buf.length) return [buf, 0];
    const lh = Buffer.from(buf.subarray(lo, lo + 30)), lextra = buf.subarray(lo + 30 + lnlen, lo + 30 + lnlen + lelen);
    const [nameOut, kn] = swapZipName(name, pairs, boundary), [lnameOut] = swapZipName(Buffer.from(buf.subarray(lo + 30, lo + 30 + lnlen)), pairs, boundary);
    hits += kn;
    let data = Buffer.from(buf.subarray(lo + 30 + lnlen + lelen, lo + 30 + lnlen + lelen + csize)), usize = cen.readUInt32LE(24), crc = cen.readUInt32LE(16);
    if (method === 8) {
      let raw; try { raw = zlib.inflateRawSync(data, { maxOutputLength: ZIP_LIMIT * 2 }); } catch { /* 损坏压缩流退回原档 */ return [buf, 0]; }
      const k = boundary ? swapBufBoundaryInPlace(raw, pairs, true) : swapBufInPlace(raw, pairs);
      if (k) { hits += k; data = zlib.deflateRawSync(raw, { level: 9 }); usize = raw.length; crc = crc32(raw); cen.writeUInt32LE(data.length, 20); cen.writeUInt32LE(usize, 24); cen.writeUInt32LE(crc, 16); }
    } else if (method === 0) {
      const k = boundary ? swapBufBoundaryInPlace(data, pairs, true) : swapBufInPlace(data, pairs);
      if (k) { hits += k; crc = crc32(data); cen.writeUInt32LE(crc, 16); }
    } else return [buf, 0];
    lh.writeUInt16LE(lh.readUInt16LE(6) & ~8, 6); cen.writeUInt16LE(cen.readUInt16LE(8) & ~8, 8); cen.writeUInt32LE(pos - base, 42);
    lh.writeUInt32LE(data.length, 18); lh.writeUInt32LE(usize, 22); lh.writeUInt32LE(crc, 14);
    locals.push(lh, lnameOut, lextra, data); cens.push(cen, nameOut, extra, comment);
    pos += 30 + lnlen + lelen + data.length;
  }
  if (!hits) return [buf, 0];
  const cd = Buffer.concat(cens), e = Buffer.from(buf.subarray(eocd, eocd + 22));
  e.writeUInt32LE(cd.length, 12); e.writeUInt32LE(pos - base, 16);
  return [Buffer.concat([buf.subarray(0, base), ...locals, cd, e, buf.subarray(eocd + 22)]), hits];
}

function breakHardlink(file, mode) {
  const tmp = file + ".reloc-tmp";
  try { fs.copyFileSync(file, tmp); fs.chmodSync(tmp, mode & 0o7777); fs.renameSync(tmp, file); }
  catch (e) { try { fs.rmSync(tmp, { force: true }); } catch { /* 清理失败忽略 */ } throw e; }
}

export function writePatchedFile(file, st, data) {
  const cur = lstatOrNull(file);
  if (cur && cur.isSymbolicLink()) throw new Error("refuse atomic write over symlink: " + file);
  const perm = (st && typeof st.mode === "number" ? st.mode : (cur ? cur.mode : 0o644)) & 0o7777;
  const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
  const tmp = path.join(path.dirname(file), `.tmp.${process.pid}.${Math.random().toString(36).slice(2, 10)}`);
  let fd = -1;
  try {
    fd = fs.openSync(tmp, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | (fs.constants.O_NOFOLLOW || 0), 0o600);
    for (let off = 0; off < buf.length;) off += fs.writeSync(fd, buf, off, buf.length - off);
    fs.closeSync(fd); fd = -1;
    try { fs.chmodSync(tmp, perm); } catch { /* 忽略权限恢复失败 */ }
    if (lstatOrNull(file)?.isSymbolicLink()) throw new Error("refuse rename over symlink: " + file);
    fs.renameSync(tmp, file);
  } catch (e) {
    if (fd >= 0) { try { fs.closeSync(fd); } catch { /* 忽略关闭错误 */ } }
    try { fs.unlinkSync(tmp); } catch { /* 清理临时文件失败忽略 */ }
    throw e;
  }
}
function hasPharTail(file, size) {
  if (size <= 32) return false;
  let fd = -1;
  try { fd = fs.openSync(file, "r"); const t = Buffer.alloc(4); return fs.readSync(fd, t, 0, 4, size - 4) === 4 && t.toString("latin1") === "GBMB"; }
  catch { /* 读取尾部失败视为非 PHAR */ return false; } finally { if (fd >= 0) try { fs.closeSync(fd); } catch { /* 忽略关闭错误 */ } }
}
async function relocateLargeFile(file, st, pairs, yieldFn, cancelled, boundary = false) {
  if (st.nlink > 1) breakHardlink(file, st.mode);
  const perm = st.mode & 0o7777, needChmod = (perm & 0o200) === 0;
  if (needChmod) fs.chmodSync(file, perm | 0o200);
  const fd = fs.openSync(file, "r+"), buf = Buffer.allocUnsafe(CHUNK_SIZE);
  let totalHits = 0;
  try {
    for (let pos = 0; pos < st.size;) {
      if (cancelled && cancelled()) throw new Error("cancelled");
      const n = fs.readSync(fd, buf, 0, Math.min(CHUNK_SIZE, st.size - pos), pos);
      if (n <= 0) break;
      const isEof = pos + n >= st.size, k = boundary ? swapBufBoundaryInPlace(buf.subarray(0, n), pairs, isEof, isEof ? n : Math.max(0, n - OVERLAP)) : swapBufInPlace(buf.subarray(0, n), pairs);
      if (k > 0) { fs.writeSync(fd, buf, 0, n, pos); totalHits += k; }
      if (isEof) break;
      pos += n > OVERLAP ? n - OVERLAP : n;
      if (yieldFn) await yieldFn();
    }
  } finally { fs.closeSync(fd); if (needChmod) try { fs.chmodSync(file, perm); } catch { /* 忽略只读权限恢复失败 */ } }
  return totalHits;
}
export function hasElfMagic(file) {
  let fd = -1;
  try { fd = fs.openSync(file, "r"); const h = Buffer.alloc(4); return fs.readSync(fd, h, 0, 4, 0) === 4 && h[0] === 0x7f && h[1] === 0x45 && h[2] === 0x4c && h[3] === 0x46; }
  catch { /* 不可读文件视为非 ELF */ return false; } finally { if (fd >= 0) try { fs.closeSync(fd); } catch { /* 忽略关闭错误 */ } }
}
export async function patchElfWithPairs(file, st, pairs, { yieldFn, cancelled } = {}) {
  if (!pairs.length || !st || st.size < 4) return 0;
  if (st.size <= SMALL_LIMIT) { const raw = fs.readFileSync(file), k = swapBufBoundaryInPlace(raw, pairs, true); if (k > 0) writePatchedFile(file, st, raw); return k; }
  return relocateLargeFile(file, st, pairs, yieldFn, cancelled, true);
}
export async function relocateTree(stageUsr, fromPkg, toPkg, { yieldFn, cancelled } = {}) {
  const pairs = makePairs(fromPkg, toPkg), stats = { files: 0, links: 0, paths: 0, hits: 0 };
  if (!pairs.length) return stats;
  async function renameDirs(rel) {
    const abs = rel ? path.join(stageUsr, rel) : stageUsr;
    let ents; try { ents = fs.readdirSync(abs, { withFileTypes: true }); } catch { /* 忽略不可读目录 */ return; }
    for (const d of ents) {
      if (cancelled && cancelled()) throw new Error("cancelled");
      if (!d.isDirectory()) continue;
      await renameDirs(rel ? rel + "/" + d.name : d.name);
      if (d.name === fromPkg && /(?:^|\/)data\/(?:data|user\/0)$/.test(rel) && !lstatOrNull(path.join(abs, toPkg))) { fs.renameSync(path.join(abs, fromPkg), path.join(abs, toPkg)); stats.paths++; }
    }
  }
  await renameDirs("");
  let seen = 0;
  async function walk(rel) {
    const abs = rel ? path.join(stageUsr, rel) : stageUsr;
    let ents; try { ents = fs.readdirSync(abs, { withFileTypes: true }); } catch { /* 忽略不可读目录 */ return; }
    for (const d of ents) {
      if (cancelled && cancelled()) throw new Error("cancelled");
      const r = rel ? rel + "/" + d.name : d.name, f = path.join(stageUsr, r);
      if (d.isDirectory()) { await walk(r); continue; }
      if (d.isSymbolicLink()) { const t = fs.readlinkSync(f), t2 = swapStr(t, fromPkg, toPkg); if (t2 !== t) { fs.unlinkSync(f); fs.symlinkSync(t2, f); stats.links++; stats.hits++; } }
      else if (d.isFile()) {
        const st = fs.lstatSync(f);
        if (st.size > 0) {
          if (looksLikeZip(r) && st.size <= ZIP_LIMIT) { const [out, k] = rewriteZip(fs.readFileSync(f), pairs); if (k > 0) { writePatchedFile(f, st, out); stats.files++; stats.hits += k; } }
          else if (st.size <= SMALL_LIMIT) { const raw = fs.readFileSync(f), k = r.endsWith(".list") ? swapDpkgListInPlace(raw, fromPkg, toPkg) : swapBufInPlace(raw, pairs); if (k > 0) { writePatchedFile(f, st, raw); stats.files++; stats.hits += k; } }
          else { const k = await relocateLargeFile(f, st, pairs, yieldFn, cancelled); if (k > 0) { stats.files++; stats.hits += k; } }
        }
      }
      if ((++seen & 63) === 0 && yieldFn) await yieldFn();
    }
  }
  await walk("");
  return stats;
}
const PKG_PATH_RE = /\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)(?:\/files(?:\/(?:usr|home))?)?\/?$/;
const escRe = (s) => String(s).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
const extractPkgName = (s) => { const c = String(s || "").replace(/\/+$/, ""); return !c ? "" : (!c.includes("/") ? c : ((PKG_PATH_RE.exec(c) || [])[1] || "")); };
export function resolveBinaryTargetPkg(ownPkg, fromPkg, { fallbackPkg = DEFAULT_BINARY_TARGET_PKG } = {}) {
  const own = String(ownPkg || ""), from = String(fromPkg || ""), fb = String(fallbackPkg || "");
  if (!own || !from) return "";
  return (own.length === from.length || shortSymlinkNames(own, from.length)) ? own : (fb && fb.length === from.length ? fb : "");
}
export function isBinaryBuffer(buf) {
  if (!Buffer.isBuffer(buf) || buf.length === 0) return false;
  if (buf.length >= 4 && ((buf[0] === 0x7f && buf[1] === 0x45 && buf[2] === 0x4c && buf[3] === 0x46) || (buf[0] === 0x50 && buf[1] === 0x4b && (buf[2] === 0x03 || buf[2] === 0x05 || buf[2] === 0x07)))) return true;
  return (buf.length > 32 && buf.subarray(-4).toString("latin1") === "GBMB") || buf.indexOf(0) >= 0;
}

const ANDROID_USR_TAIL_RE = /(?:^|\/)(data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)\/files\/usr)$/;
const NESTED_MIRROR_SEG_RE = /(^|\/)data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)(\/files\/(?:usr|home)|\/files)?(?=\/|$)/g;
const MIRROR_CONTAINER_RE = /^(?:(.*)\/)?data\/(?:data|user(?:\/\d+)?|user_de(?:\/\d+)?)$/;
const LIST_OUTER_USR_RE = /^(\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)\/files\/usr)(?:\/(.*))?$/;
const LIST_OUTER_DATA_RE = /^\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)(\/files)?$/;
const DEFAULT_FOREIGN_PKGS = ["ha.chi.neo", "cc.codroid", "com.termux"];
const lstatOrNull = (p) => { try { return fs.lstatSync(p); } catch { /* 路径不存在时返回 null */ return null; } };
const isRealDir = (p) => { const st = lstatOrNull(p); return !!st && st.isDirectory(); };

export function isManifestOrFilesMeta(rel) {
  if (!rel) return false;
  if (rel === ".devkit-manifest" || rel === "libexec/devkit/MANIFEST" || rel === "libexec/devkit/FILES") return true;
  return /^libexec\/devkit\/(?:modules|components)\/[^/]+\/(?:MANIFEST(?:\.local)?|FILES)$/.test(rel);
}
export function buildMirrorSpec(targetPrefix, extraFromPkgs = []) {
  const targetUsr = String(targetPrefix || "").replace(/\/+$/, ""), m = ANDROID_USR_TAIL_RE.exec(targetUsr), toPkg = m ? m[2] : extractPkgName(targetUsr);
  if (!toPkg || /[\\/]/.test(toPkg)) return null;
  const targetMirrorUsr = m ? m[1] : `data/data/${toPkg}/files/usr`, targetMirrorData = targetMirrorUsr.slice(0, -10);
  const targetDataDir = targetUsr.endsWith("/files/usr") ? targetUsr.slice(0, -10) : "", mirrorPkgs = new Set([...DEFAULT_FOREIGN_PKGS, toPkg]);
  for (const p of extraFromPkgs || []) if (p && !/[\\/]/.test(p)) mirrorPkgs.add(p);
  return { toPkg, targetUsr, targetDataDir, targetMirrorUsr, targetMirrorData, mirrorPkgs, foreignPkgs: new Set([...mirrorPkgs].filter((p) => p !== toPkg)) };
}
export function canonicalizeMirrorRel(rel, spec) {
  if (!rel || !spec || !rel.includes("data/")) return rel;
  return rel.replace(NESTED_MIRROR_SEG_RE, (full, lead, pkg, sub) => !spec.mirrorPkgs.has(pkg) ? full
    : (sub === "/files/usr" ? lead + spec.targetMirrorUsr : (sub === "/files/home" ? lead + spec.targetMirrorData + "/files/home" : (sub === "/files" ? lead + spec.targetMirrorData + "/files" : lead + spec.targetMirrorData))));
}
export function resolveExistingMirrorRel(usrDir, rel, spec) {
  if (!rel || !spec || !rel.includes("data/")) return rel;
  const cand = canonicalizeMirrorRel(rel, spec);
  return cand !== rel && lstatOrNull(path.join(usrDir, cand)) ? cand : rel;
}
export function verifyNoSymlinkChain(baseDir, relPath, mustExist = true) {
  const raw = String(relPath || "");
  if (raw.startsWith("/") || raw.includes("\0")) return false;
  const segs = raw.split("/").filter(Boolean);
  if (segs.some((s) => s === "." || s === "..")) return false;
  let cur = baseDir;
  for (const seg of segs) {
    cur = path.join(cur, seg);
    const st = lstatOrNull(cur);
    if (!st) return !mustExist;
    if (st.isSymbolicLink() || !st.isDirectory()) return false;
  }
  return true;
}
function mergeMoveDirNoSymlinkRename(srcDir, dstDir, rewriteLink) {
  const sp = path.resolve(srcDir), dp = path.resolve(dstDir);
  if (sp === dp || dp.startsWith(sp + path.sep) || sp.startsWith(dp + path.sep) || !isRealDir(sp)) return 0;
  const dstSt = lstatOrNull(dp);
  if (dstSt && (dstSt.isSymbolicLink() || !dstSt.isDirectory())) return 0;
  if (!dstSt) fs.mkdirSync(dp, { recursive: true });
  let moved = 0, ents;
  try { ents = fs.readdirSync(sp, { withFileTypes: true }); } catch { /* 忽略不可读或已移走目录 */ return 0; }
  for (const d of ents) {
    const src = path.join(sp, d.name), dst = path.join(dp, d.name);
    try {
      if (d.isDirectory()) { moved += mergeMoveDirNoSymlinkRename(src, dst, rewriteLink); continue; }
      const exDst = lstatOrNull(dst);
      if (exDst && exDst.isDirectory()) continue;
      if (d.isSymbolicLink()) {
        const lt = fs.readlinkSync(src), nt = rewriteLink ? rewriteLink(lt) : lt;
        if (exDst) try { fs.unlinkSync(dst); } catch (ue) { if (ue?.code !== "ENOENT") throw ue; }
        fs.symlinkSync(nt || lt, dst);
        try { fs.unlinkSync(src); } catch (ue) { if (ue?.code !== "ENOENT") throw ue; }
        moved++; continue;
      }
      fs.mkdirSync(path.dirname(dst), { recursive: true }); moveEntryNoSymlinkRename(src, dst); moved++;
    } catch (e) { if (e?.code !== "ENOENT") throw e; }
  }
  try { fs.rmdirSync(sp); } catch { /* 目录非空或已移除时保留 */ }
  return moved;
}
function pruneEmptyAncestors(startDir, stopExclusive) {
  const stop = path.resolve(stopExclusive);
  for (let cur = path.resolve(startDir); cur !== stop && cur.startsWith(stop + path.sep); cur = path.dirname(cur)) {
    if (lstatOrNull(cur)) { try { fs.rmdirSync(cur); } catch { /* 非空目录停止上卷 */ break; } }
  }
}
export function relocateMirrorsUnderDataDir(mirrorRoot, spec, rewriteLink) {
  const dataDir = path.join(mirrorRoot, "data");
  if (!isRealDir(dataDir)) return { movedDirs: 0, movedFiles: 0 };
  let realMr; try { realMr = fs.realpathSync(mirrorRoot); } catch { /* 忽略不可解析镜像根 */ return { movedDirs: 0, movedFiles: 0 }; }
  const cands = [], dd = path.join(dataDir, "data");
  if (isRealDir(dd)) for (const d of fs.readdirSync(dd, { withFileTypes: true })) if (d.isDirectory() && spec.mirrorPkgs.has(d.name)) cands.push(`data/data/${d.name}`);
  for (const kind of ["user", "user_de"]) {
    const ur = path.join(dataDir, kind);
    if (!isRealDir(ur)) continue;
    for (const u of fs.readdirSync(ur, { withFileTypes: true })) if (u.isDirectory() && /^\d+$/.test(u.name))
      for (const p of fs.readdirSync(path.join(ur, u.name), { withFileTypes: true })) if (p.isDirectory() && spec.mirrorPkgs.has(p.name)) cands.push(`data/${kind}/${u.name}/${p.name}`);
  }
  let movedDirs = 0, movedFiles = 0;
  for (const candData of cands) {
    if (candData === spec.targetMirrorData) continue;
    for (const [srcRel, dstRel] of [[`${candData}/files/usr`, spec.targetMirrorUsr], [`${candData}/files/home`, `${spec.targetMirrorData}/files/home`], [candData, spec.targetMirrorData]]) {
      if (!verifyNoSymlinkChain(mirrorRoot, srcRel, true) || !verifyNoSymlinkChain(mirrorRoot, dstRel, false)) continue;
      const src = path.join(mirrorRoot, srcRel), dst = path.join(mirrorRoot, dstRel);
      if (lstatOrNull(dst)) { let rd = ""; try { rd = fs.realpathSync(dst); } catch { /* 忽略不可解析目标 */ } if (!rd || !rd.startsWith(realMr + path.sep)) continue; }
      movedFiles += mergeMoveDirNoSymlinkRename(src, dst, rewriteLink); movedDirs++; pruneEmptyAncestors(src, mirrorRoot);
    }
  }
  return { movedDirs, movedFiles };
}
export async function relocateNestedMirrorDirs(rootDir, spec, { yieldFn, cancelled, rewriteLink } = {}) {
  const out = { movedDirs: 0, movedFiles: 0 };
  if (!rootDir || !spec || !isRealDir(rootDir)) return out;
  const mirrorRoots = [], stack = [rootDir];
  while (stack.length) {
    if (cancelled && cancelled()) throw new Error("cancelled");
    const cur = stack.pop();
    let ents; try { ents = fs.readdirSync(cur, { withFileTypes: true }); } catch { /* 忽略不可读目录 */ continue; }
    for (const d of ents) {
      if (!d.isDirectory() || (cur === rootDir && d.name === "tmp")) continue;
      if (d.name === "data") mirrorRoots.push(cur); else stack.push(path.join(cur, d.name));
    }
  }
  for (const mr of mirrorRoots) {
    if (cancelled && cancelled()) throw new Error("cancelled");
    const r = relocateMirrorsUnderDataDir(mr, spec, rewriteLink);
    out.movedDirs += r.movedDirs; out.movedFiles += r.movedFiles;
    if (yieldFn) await yieldFn();
  }
  return out;
}
function targetContainerRels(rootPrefix, targetMirrorData) {
  const idx = targetMirrorData.lastIndexOf("/");
  if (idx <= 0) return [];
  const parts = targetMirrorData.slice(0, idx).split("/"), out = [];
  let cur = rootPrefix;
  for (let i = 0; i < parts.length; i++) { cur = cur && !cur.endsWith("/") ? `${cur}/${parts[i]}` : `${cur}${parts[i]}`; if (i >= 1) out.push(cur); }
  return out;
}
export function rewriteDpkgListText(usrDir, txt, spec) {
  if (!txt || !spec) return txt;
  const trailingNl = txt.endsWith("\n"), lines = txt.split("\n"), limit = trailingNl ? lines.length - 1 : lines.length, out = [], emitted = new Set();
  let changed = false;
  for (let i = 0; i < limit; i++) {
    const raw = lines[i], cr = raw.endsWith("\r"), clean = cr ? raw.slice(0, -1) : raw;
    const pushLine = (l) => { if (emitted.has(l)) { changed = true; return; } emitted.add(l); out.push(cr ? l + "\r" : l); };
    let outer = null, rel = null, matchedUsr = false;
    if (clean === spec.targetUsr) { outer = spec.targetUsr; matchedUsr = true; }
    else if (clean.startsWith(spec.targetUsr + "/")) { outer = spec.targetUsr; rel = clean.slice(spec.targetUsr.length + 1); matchedUsr = true; }
    else { const m = LIST_OUTER_USR_RE.exec(clean); if (m && spec.mirrorPkgs.has(m[2])) { outer = m[1]; rel = m[3] ?? null; matchedUsr = true; } }
    if (matchedUsr) {
      if (rel === null) { if (outer !== spec.targetUsr) changed = true; pushLine(spec.targetUsr); continue; }
      const mc = MIRROR_CONTAINER_RE.exec(rel);
      if (mc && !lstatOrNull(path.join(usrDir, rel))) {
        const root = mc[1] ? mc[1] + "/" : "";
        if (lstatOrNull(path.join(usrDir, root + spec.targetMirrorData))) { changed = true; for (const crRel of targetContainerRels(root, spec.targetMirrorData)) pushLine(`${spec.targetUsr}/${crRel}`); continue; }
      }
      const mapped = resolveExistingMirrorRel(usrDir, rel, spec);
      if (outer !== spec.targetUsr || mapped !== rel) changed = true;
      pushLine(`${spec.targetUsr}/${mapped}`); continue;
    }
    const md = LIST_OUTER_DATA_RE.exec(clean);
    if (spec.targetDataDir && md && spec.foreignPkgs.has(md[1])) { const next = spec.targetDataDir + (md[2] || ""); if (next !== clean) changed = true; pushLine(next); continue; }
    pushLine(clean);
  }
  return changed ? out.join("\n") + (trailingNl ? "\n" : "") : txt;
}
export function syncMirrorFilesList(usrDir, filePath, spec) {
  const st = lstatOrNull(filePath);
  if (!spec || !st || st.isSymbolicLink() || !st.isFile()) return false;
  const raw = fs.readFileSync(filePath, "utf8"), trailingNl = raw.endsWith("\n"), lines = raw.split("\n"), limit = trailingNl ? lines.length - 1 : lines.length, out = [];
  let changed = false;
  for (let i = 0; i < limit; i++) { const mapped = resolveExistingMirrorRel(usrDir, lines[i], spec); if (mapped !== lines[i]) changed = true; out.push(mapped); }
  if (!changed) return false;
  writePatchedFile(filePath, st, Buffer.from(out.join("\n") + (trailingNl ? "\n" : ""), "utf8"));
  return true;
}

export function buildCrossPkgReplacer(fromPrefixOrPkg, toPrefix) {
  const dstPrefix = String(toPrefix || "").replace(/\/+$/, "");
  if (!dstPrefix) return { replace: null, fromPkgs: [], toPkg: "" };
  const dstFiles = dstPrefix.endsWith("/files/usr") ? dstPrefix.slice(0, -4) : "", dstHome = dstFiles ? `${dstFiles}/home` : "";
  const toPkg = extractPkgName(dstPrefix), mirrorSpec = buildMirrorSpec(dstPrefix), fromPkgs = [], litPrefixes = [], seenPkg = new Set(), seenLit = new Set();
  for (const rawSpec of Array.isArray(fromPrefixOrPkg) ? fromPrefixOrPkg : [fromPrefixOrPkg]) {
    const s = String(rawSpec || "").replace(/\/+$/, ""), fromPkg = s ? extractPkgName(s) : "";
    if (!s) continue;
    if (fromPkg) { if (!seenPkg.has(fromPkg) && !(fromPkg === toPkg && (!s.includes("/") || s === dstPrefix))) { seenPkg.add(fromPkg); fromPkgs.push(fromPkg); } }
    else if (s !== dstPrefix && !seenLit.has(s)) { seenLit.add(s); litPrefixes.push(s); }
  }
  if (!fromPkgs.length && !litPrefixes.length) return { replace: null, fromPkgs, toPkg };
  const pkgAlt = fromPkgs.map(escRe).join("|"), litAlt = [...litPrefixes].sort((a, b) => b.length - a.length).map(escRe).join("|");
  const pkgSuffix = dstFiles ? "/files(/(?:usr|home))?(?![A-Za-z0-9_-])" : "/files(/usr)(?![A-Za-z0-9_-])", normalParts = [], listParts = [];
  if (pkgAlt) {
    normalParts.push(`/data/(?:data|user/\\d+|user_de/\\d+)/(?:${pkgAlt})${pkgSuffix}`);
    listParts.push(`(/data/(?:data|user/\\d+|user_de/\\d+)/)(?:${pkgAlt})${toPkg && fromPkgs.some((p) => p !== toPkg) ? `(?:(/files(/(?:usr|home))?)(?![A-Za-z0-9_-])|(?=$|[\\r\\n/]))` : `(${pkgSuffix})`}`);
  }
  if (litAlt) { normalParts.push(`(?:${litAlt})(?![A-Za-z0-9_-])`); listParts.push(`(?:${litAlt})(?![A-Za-z0-9_-])`); }
  const normalRe = new RegExp(normalParts.join("|"), "g"), listRe = new RegExp(listParts.join("|"), "g");
  const replace = (str, isListFile) => {
    let hits = 0;
    if (isListFile && pkgAlt) return [str.replace(listRe, (_, lead, hasFiles, sub) => { hits++; return !lead || sub === "/usr" ? dstPrefix : (sub === "/home" && dstHome ? dstHome : (hasFiles && dstFiles ? dstFiles : (mirrorSpec ? "/" + mirrorSpec.targetMirrorData : (toPkg ? lead + toPkg : dstPrefix)))); }), hits];
    return [str.replace(normalRe, (m, sub) => { hits++; return sub === "/usr" ? dstPrefix : (sub === "/home" && dstHome ? dstHome : (m.endsWith("/files") && dstFiles ? dstFiles : dstPrefix)); }), hits];
  };
  return { replace, fromPkgs, toPkg };
}

/** 轨道 2：跨包变长迁移软链、嵌套镜像目录与 UTF-8 文本文件（覆盖 /files/usr 与 /files/home），跳过 ELF/ZIP/PHAR/含 NUL。 */
export async function relocateCrossPkgTextAndLinks(target, fromPrefixOrPkg, toPrefix, { yieldFn, cancelled } = {}) {
  const stats = { files: 0, links: 0, paths: 0, hits: 0, skippedBinary: 0 }, { replace, fromPkgs } = buildCrossPkgReplacer(fromPrefixOrPkg, toPrefix);
  if (!replace) return stats;
  const mirrorSpec = buildMirrorSpec(toPrefix, fromPkgs);
  let seen = 0;
  function processEntry(f, relHint, rootDir) {
    const st = lstatOrNull(f);
    if (!st) return;
    if (st.isSymbolicLink()) {
      const t = fs.readlinkSync(f);
      if (!t.startsWith("/")) return;
      const [t2, k] = replace(t, false);
      if (k > 0 && t2 !== t) { fs.unlinkSync(f); fs.symlinkSync(t2, f); stats.links++; stats.hits += k; }
      return;
    }
    if (!st.isFile() || st.size <= 0) return;
    const name = relHint || path.basename(f);
    if (isManifestOrFilesMeta(name)) return;
    if (st.size > TEXT_LIMIT || looksLikeZip(name)) { stats.skippedBinary++; return; }
    const raw = fs.readFileSync(f);
    if (isBinaryBuffer(raw)) { stats.skippedBinary++; return; }
    const txt = raw.toString("utf8");
    if (!Buffer.from(txt, "utf8").equals(raw)) { stats.skippedBinary++; return; }
    const isDpkgList = /^var\/lib\/dpkg\/info\/[^/]+\.list$/.test(name);
    if (isDpkgList && rootDir && mirrorSpec && fromPkgs.length) {
      const out = rewriteDpkgListText(rootDir, txt, mirrorSpec);
      if (out !== txt) { writePatchedFile(f, st, Buffer.from(out, "utf8")); stats.files++; stats.hits++; }
      return;
    }
    const [out, k] = replace(txt, isDpkgList);
    if (k > 0 && out !== txt) { writePatchedFile(f, st, Buffer.from(out, "utf8")); stats.files++; stats.hits += k; }
  }
  async function walkDir(rootDir, rel) {
    const abs = rel ? path.join(rootDir, rel) : rootDir;
    let ents; try { ents = fs.readdirSync(abs, { withFileTypes: true }); } catch { /* 忽略不可读目录 */ return; }
    for (const d of ents) {
      if (cancelled && cancelled()) throw new Error("cancelled");
      const r = rel ? rel + "/" + d.name : d.name, f = path.join(rootDir, r);
      if (d.isDirectory()) { await walkDir(rootDir, r); continue; }
      processEntry(f, r, rootDir);
      if ((++seen & 63) === 0 && yieldFn) await yieldFn();
    }
  }
  for (const item of Array.isArray(target) ? target : [target]) {
    const st = typeof item === "string" && item ? lstatOrNull(item) : null;
    if (!st) continue;
    if (st.isDirectory()) { if (mirrorSpec) stats.paths += (await relocateNestedMirrorDirs(item, mirrorSpec, { yieldFn, cancelled })).movedDirs; await walkDir(item, ""); }
    else { processEntry(item, path.basename(item), null); if ((++seen & 63) === 0 && yieldFn) await yieldFn(); }
  }
  return stats;
}

async function relocateBinaryShortSymlinks(stageUsr, fromPkgs, ownPkg, { yieldFn, cancelled } = {}) {
  const pairs = makeShortSymlinkPairs(fromPkgs, ownPkg), stats = { files: 0, hits: 0 };
  if (!pairs.length) return stats;
  let seen = 0;
  async function walk(rel) {
    const abs = rel ? path.join(stageUsr, rel) : stageUsr;
    let ents; try { ents = fs.readdirSync(abs, { withFileTypes: true }); } catch { /* 忽略不可读目录 */ return; }
    for (const d of ents) {
      if (cancelled && cancelled()) throw new Error("cancelled");
      const r = rel ? rel + "/" + d.name : d.name, f = path.join(stageUsr, r);
      if (d.isDirectory()) { await walk(r); continue; }
      if (!d.isFile() || isElfSkipRel(r)) continue;
      const st = fs.lstatSync(f);
      if (st.size > 0) {
        if (looksLikeZip(r) && st.size <= ZIP_LIMIT) { const [out, k] = rewriteZip(fs.readFileSync(f), pairs, { boundary: true }); if (k > 0) { writePatchedFile(f, st, out); stats.files++; stats.hits += k; } }
        else if (st.size <= SMALL_LIMIT) {
          const raw = fs.readFileSync(f);
          if ((raw.length > 32 && raw.subarray(-4).toString("latin1") === "GBMB") || (!isBinaryBuffer(raw) && Buffer.from(raw.toString("utf8"), "utf8").equals(raw))) continue;
          const k = swapBufBoundaryInPlace(raw, pairs, true);
          if (k > 0) { writePatchedFile(f, st, raw); stats.files++; stats.hits += k; }
        } else if (!hasPharTail(f, st.size)) { const k = await relocateLargeFile(f, st, pairs, yieldFn, cancelled, true); if (k > 0) { stats.files++; stats.hits += k; } }
      }
      if ((++seen & 63) === 0 && yieldFn) await yieldFn();
    }
  }
  await walk("");
  return stats;
}
/** 组件暂存区双轨迁移入口（必须在 MANIFEST 逐文件哈希校验通过后调用）。 */
export async function relocateComponentStage(stageUsr, { fromPkg, ownPkg, toPrefix, compat = true, fallbackPkg = DEFAULT_BINARY_TARGET_PKG, yieldFn, cancelled } = {}) {
  const binaryTargetPkg = resolveBinaryTargetPkg(ownPkg, fromPkg, { fallbackPkg }), srcLen = (fromPkg || fallbackPkg || "").length || 10;
  const shortNames = ownPkg && ownPkg !== fromPkg ? shortSymlinkNames(ownPkg, srcLen) : null;
  const out = { files: 0, links: 0, paths: 0, hits: 0, skippedBinary: 0, binaryTargetPkg, shortSymlinks: shortNames, didTrack1: false, didTrack2: false, summary: "" };
  const addT2 = (t) => { out.files += t.files; out.links += t.links; out.paths += t.paths; out.hits += t.hits; out.skippedBinary += t.skippedBinary; out.didTrack2 = true; };
  if (shortNames) {
    const cleanPre = String(toPrefix || "").replace(/\/+$/, ""), sources = [...new Set([fromPkg, fallbackPkg, "com.termux"].filter((p) => p && p !== ownPkg))];
    if (cleanPre.endsWith("/files/usr")) ensureShortSymlinks(path.dirname(path.dirname(cleanPre)), ownPkg);
    if (toPrefix) addT2(await relocateCrossPkgTextAndLinks(stageUsr, sources, toPrefix, { yieldFn, cancelled }));
    const t1 = await relocateBinaryShortSymlinks(stageUsr, sources, ownPkg, { yieldFn, cancelled });
    out.files += t1.files; out.hits += t1.hits; out.didTrack1 = true;
    out.summary = `${fromPkg || fallbackPkg} → ${ownPkg}/${shortNames.usr}（二进制） + ${ownPkg}（软链/脚本）`;
    return out;
  }
  if (compat) {
    if (!binaryTargetPkg) throw new Error("incompatible package id for relocation");
    if (binaryTargetPkg !== fromPkg) { const t1 = await relocateTree(stageUsr, fromPkg, binaryTargetPkg, { yieldFn, cancelled }); out.files += t1.files; out.links += t1.links; out.paths += t1.paths; out.hits += t1.hits; out.didTrack1 = true; }
  }
  if (ownPkg && binaryTargetPkg && ownPkg !== binaryTargetPkg && toPrefix) {
    addT2(await relocateCrossPkgTextAndLinks(stageUsr, compat && fromPkg && fromPkg !== binaryTargetPkg ? [binaryTargetPkg, fromPkg] : [binaryTargetPkg], toPrefix, { yieldFn, cancelled }));
  }
  out.summary = out.didTrack1 && out.didTrack2 ? `${fromPkg} → ${binaryTargetPkg}（二进制） + ${ownPkg}（软链/脚本）` : (out.didTrack1 ? `${fromPkg} → ${binaryTargetPkg}` : (out.didTrack2 ? `${binaryTargetPkg} → ${ownPkg}（软链/脚本）` : ""));
  return out;
}
