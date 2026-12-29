// ─────────────────────────────────────────────────────────────────────
//  bookmarks-export.mjs —— 书签完整正文 Markdown 导出与原子安全发布（L3）
// ─────────────────────────────────────────────────────────────────────
import { spawnSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, LAST_LANG, PREFIX, log, tr, tz } from "./config.mjs";
import { NAMES, findSessionFile, peekSession } from "./sessions.mjs";
import { getSessionEditSnapshot } from "./sessionops.mjs";
import { findLineOffset, lineHas, readSessionForward } from "./transcript.mjs";

const MAX_BM_EXPORT_BYTES = 512 << 10;
const MAX_TOTAL_EXPORT_BYTES = 32 << 20;
const MIN_FREE_EXPORT_BYTES = 16 << 20;
const HARDLINK_UNSUPPORTED_CODES = new Set(["EACCES", "EPERM", "EOPNOTSUPP", "ENOTSUP", "ENOSYS", "EXDEV"]);
// Linux >= 3.15 内核原生实现 RENAME_NOREPLACE 的文件系统；无 python3 直调系统调用时，仅允许在这些文件系统上使用 mv --update=none-fail --no-copy，
// 绝不在 fuse / sdcardfs / vfat / exfat / 未知卷上信任 GNU mv（其 gnulib 遇 EINVAL/ENOSYS 会静默退化成非原子 lstat+renameat，R3-H01）
const NATIVE_RENAME_NOREPLACE_FS = new Set([
  "f2fs", "ext4", "ext3", "ext2", "xfs", "btrfs", "tmpfs", "ramfs", "shmem", "overlay", "erofs", "ubifs", "jfs", "nilfs2",
]);
const PY_RENAME_NOREPLACE_CODE = [
  "import ctypes,errno,os,platform,sys",
  "nr={'aarch64':276,'arm64':276,'x86_64':316,'amd64':316,'armv7l':382,'armv8l':382,'i686':353,'i386':353,'riscv64':276}.get(platform.machine().lower())",
  "sys.exit(120) if nr is None else None",
  "try:\n libc=ctypes.CDLL(None,use_errno=True)\nexcept Exception:\n libc=ctypes.CDLL('libc.so',use_errno=True)",
  "libc.syscall.restype=ctypes.c_long",
  "s,d=os.fsencode(sys.argv[1]),os.fsencode(sys.argv[2])",
  "ctypes.set_errno(0)",
  "rc=libc.syscall(ctypes.c_long(nr),ctypes.c_int(-100),ctypes.c_char_p(s),ctypes.c_int(-100),ctypes.c_char_p(d),ctypes.c_uint(1))",
  "sys.exit(0) if rc==0 else None",
  "e=ctypes.get_errno();sys.stdout.write(str(e));sys.exit(10 if e==errno.EEXIST else 11)",
].join("\n");

const exportHttpErr = (status, safeMsg) => Object.assign(new Error(safeMsg), { status, safeMsg });

const isCompactAssistantItem = (it) =>
  it && it.role === "assistant" && (it.compact || (!it.interrupted && /^上下文已压缩[：（]/.test(String(it.text || "").trim())));

const freeExportBytes = (dir) => {
  try { const s = fs.statfsSync(dir); return s.bavail * s.bsize; }
  catch (e) { log(`bookmarks export statfs 失败，按不限空间放行: ${e?.message || e}`); return Infinity; }
};

function sliceUtf8Bytes(str, maxBytes) {
  if (maxBytes <= 0) return { text: "", truncated: str.length > 0 };
  const buf = Buffer.from(str, "utf8");
  if (buf.length <= maxBytes) return { text: str, truncated: false };
  let end = maxBytes;
  while (end > 0 && (buf[end] & 0xc0) === 0x80) end--;
  return { text: buf.subarray(0, end).toString("utf8"), truncated: true };
}

function formatExportTime(ms) {
  if (!Number.isFinite(ms) || ms <= 0) return "";
  const d = new Date(ms);
  const pad = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

function closeUnclosedFence(text) {
  const normalized = String(text || "").replace(/\r\n?/g, "\n");
  let fenceChar = "", fenceLen = 0;
  for (const rawLine of normalized.split("\n")) {
    const m = /^ {0,3}(`{3,}|~{3,})(.*)$/.exec(rawLine);
    if (!m) continue;
    const ch = m[1][0], len = m[1].length, rest = m[2];
    if (!fenceChar) {
      if (ch === "`" && rest.includes("`")) continue;
      fenceChar = ch; fenceLen = len;
    } else if (ch === fenceChar && len >= fenceLen && !rest.trim()) {
      fenceChar = ""; fenceLen = 0;
    }
  }
  return fenceChar ? `${normalized}\n${fenceChar.repeat(fenceLen)}` : normalized;
}

function writeAllSync(fd, buf) {
  let off = 0;
  while (off < buf.length) {
    const n = fs.writeSync(fd, buf, off, buf.length - off);
    if (n <= 0) throw Object.assign(new Error("short write"), { code: "EIO" });
    off += n;
  }
}

async function readFullBookmarkText(file, bm, orphanHeads = null, fh = null) {
  if (!file || !bm?.uuid) return { text: "", truncated: false, found: false };
  const fhOpt = fh ? { fh } : null;
  let startOff = -1;
  if (Number.isFinite(bm.off) && bm.off >= 0 && await lineHas(file, bm.off, bm.uuid, fhOpt)) {
    startOff = bm.off;
  } else {
    const hint = Number.isFinite(bm.off) && bm.off > 0 ? bm.off : 0;
    startOff = await findLineOffset(file, bm.uuid, hint, fhOpt);
    if (startOff < 0 && hint) startOff = await findLineOffset(file, bm.uuid, 0, fhOpt);
    if (startOff >= 0 && !await lineHas(file, startOff, bm.uuid, fhOpt)) {
      startOff = await findLineOffset(file, bm.uuid, 0, fhOpt);
      if (startOff >= 0 && !await lineHas(file, startOff, bm.uuid, fhOpt)) startOff = -1;
    }
  }
  if (startOff < 0) return { text: "", truncated: false, found: false };
  if (bm.role === "user") {
    const fwd = await readSessionForward(file, { after: startOff, limit: 8, maxAssistantText: Infinity, orphanHeads, fh });
    for (const it of fwd.items || []) {
      if (!it) continue;
      if (it.role !== "user" || it.uuid !== bm.uuid) break;
      const raw = typeof it.text === "string" ? it.text : "";
      if (!raw.trim()) return { text: "", truncated: false, found: true };
      const cut = sliceUtf8Bytes(raw, MAX_BM_EXPORT_BYTES);
      return { text: cut.text, truncated: cut.truncated, found: true };
    }
    return { text: "", truncated: false, found: false };
  }
  const parts = [];
  let cursor = startOff, totalBytes = 0, truncated = false, seenTarget = false;
  for (let chunk = 0; chunk < 64; chunk++) {
    const fwd = await readSessionForward(file, { after: cursor, limit: 80, maxAssistantText: Infinity, orphanHeads, fh });
    const items = fwd.items || [];
    let ended = false;
    for (const it of items) {
      if (!it) continue;
      const evUuid = it.eventUuid || it.uuid || null;
      if (!seenTarget) {
        if (evUuid === bm.uuid) seenTarget = true;
        else if (evUuid) return { text: "", truncated: false, found: false };
      }
      if (it.role === "user" || it.role === "system" || it.role === "note" || isCompactAssistantItem(it)) {
        ended = true;
        break;
      }
      if (seenTarget && ((it.orphanHead && evUuid !== bm.uuid) || (orphanHeads && evUuid && evUuid !== bm.uuid && orphanHeads.has(evUuid)))) {
        ended = true;
        break;
      }
      if (it.role === "assistant" && typeof it.text === "string" && it.text.trim()) {
        const sepBytes = parts.length ? 2 : 0;
        const rem = MAX_BM_EXPORT_BYTES - totalBytes - sepBytes;
        if (rem <= 0) { truncated = true; ended = true; break; }
        const cut = sliceUtf8Bytes(it.text, rem);
        if (cut.text) {
          parts.push(cut.text);
          totalBytes += sepBytes + Buffer.byteLength(cut.text, "utf8");
        }
        if (cut.truncated) { truncated = true; ended = true; break; }
      }
    }
    if (ended || fwd.next <= cursor || fwd.next >= fwd.size) break;
    if (chunk === 63 && fwd.next < fwd.size) truncated = true;
    cursor = fwd.next;
  }
  return { text: parts.join("\n\n"), truncated, found: seenTarget };
}

/** 持有单一只读文件句柄读取单条书签全文，并在读写前后核对会话编辑代次、路径、inode、size 与同尺寸 mtime（R2-H03 / R3-H05）。 */
async function readFullBookmarkConsistent(sid, b) {
  for (let attempt = 0; attempt < 3; attempt++) {
    const snap0 = getSessionEditSnapshot(sid);
    const found0 = findSessionFile(sid);
    if (!found0) return { text: "", truncated: false, found: false };
    let fh = null;
    let st0 = null;
    let stFhEnd = null;
    let full = null;
    let openChanged = false;
    try {
      fh = await fs.promises.open(found0.file, "r");
      st0 = await fh.stat();
      let pathSt0;
      try { pathSt0 = await fs.promises.stat(found0.file); }
      catch { openChanged = true; }
      if (!openChanged && (pathSt0.dev !== st0.dev || pathSt0.ino !== st0.ino)) openChanged = true;
      if (!openChanged) {
        full = await readFullBookmarkText(found0.file, b, snap0.orphans, fh);
        stFhEnd = await fh.stat();
      }
    } catch {
      return { text: "", truncated: false, found: false };
    } finally {
      if (fh) { try { await fh.close(); } catch { /* 关闭只读句柄忽略 */ } }
    }
    if (openChanged || !st0 || !stFhEnd) continue;
    const snap1 = getSessionEditSnapshot(sid);
    if (snap1.gen !== snap0.gen) continue;
    const found1 = findSessionFile(sid);
    if (!found1 || found1.file !== found0.file) continue;
    let st1;
    try { st1 = await fs.promises.stat(found1.file); }
    catch { continue; }
    if (st1.dev !== st0.dev || st1.ino !== st0.ino || st1.size < st0.size || stFhEnd.size < st0.size) continue;
    if (st1.size === st0.size && st1.mtimeMs !== st0.mtimeMs) continue;
    return full;
  }
  throw exportHttpErr(409, tz("会话在导出过程中发生了变更，请重试"));
}

function readFdRealPathStrict(fd) {
  try { return fs.readlinkSync(`/proc/self/fd/${fd}`); }
  catch (e) {
    log(`bookmarks export 校验文件描述符路径失败: ${e?.code || e?.message || e}`);
    throw exportHttpErr(403, tz("导出临时文件状态异常，已取消写入"));
  }
}

function openExportDirHandle(preferShared) {
  let useShared = false;
  if (preferShared && process.env.CCAPP_SHARED) {
    try {
      const st = fs.lstatSync(process.env.CCAPP_SHARED);
      if (st.isDirectory() && !st.isSymbolicLink()) useShared = true;
    } catch (e) { log(`bookmarks export 忽略不可用共享目录: ${e?.message || e}`); }
  }
  const base = useShared ? process.env.CCAPP_SHARED : CFG.home;
  const dir = path.join(base, "exports");
  let st = null;
  try { st = fs.lstatSync(dir); } catch (e) { if (e.code !== "ENOENT") throw e; }
  if (st) {
    if (st.isSymbolicLink() || !st.isDirectory()) throw exportHttpErr(403, tz("导出目录是个软链接，不往里写"));
  } else {
    fs.mkdirSync(dir, { recursive: true });
    st = fs.lstatSync(dir);
    if (st.isSymbolicLink() || !st.isDirectory()) throw exportHttpErr(403, tz("导出目录是个软链接，不往里写"));
  }
  const C = fs.constants;
  const dirFd = fs.openSync(dir, C.O_RDONLY | (C.O_DIRECTORY || 0) | (C.O_NOFOLLOW || 0));
  try {
    const dirStat = fs.fstatSync(dirFd);
    const realDir = fs.realpathSync(dir);
    const cur = fs.lstatSync(dir);
    if (cur.isSymbolicLink() || !cur.isDirectory() || cur.dev !== dirStat.dev || cur.ino !== dirStat.ino) {
      throw exportHttpErr(403, tz("导出目录在导出过程中被替换，已取消写入"));
    }
    const fdDirReal = fs.realpathSync(readFdRealPathStrict(dirFd));
    if (fdDirReal !== realDir) throw exportHttpErr(403, tz("导出目录是个软链接，不往里写"));
    return { dir, dirFd, realDir, dirDev: dirStat.dev, dirIno: dirStat.ino, useShared };
  } catch (e) {
    try { fs.closeSync(dirFd); } catch { /* 关闭目录 fd 忽略 */ }
    throw e;
  }
}

function closeExportDirHandle(h) {
  if (h && h.dirFd >= 0) {
    try { fs.closeSync(h.dirFd); } catch { /* 关闭目录 fd 忽略 */ }
    h.dirFd = -1;
  }
}

function assertDirHandleUnchanged(h) {
  const cur = fs.lstatSync(h.dir);
  if (cur.isSymbolicLink() || !cur.isDirectory()) throw exportHttpErr(403, tz("导出目录是个软链接，不往里写"));
  if (cur.dev !== h.dirDev || cur.ino !== h.dirIno || fs.realpathSync(h.dir) !== h.realDir) {
    throw exportHttpErr(403, tz("导出目录在导出过程中被替换，已取消写入"));
  }
  let fdDirReal = "";
  try { fdDirReal = fs.realpathSync(readFdRealPathStrict(h.dirFd)); }
  catch (e) { if (e && e.status) throw e; throw exportHttpErr(403, tz("导出目录在导出过程中被替换，已取消写入")); }
  if (fdDirReal !== h.realDir) throw exportHttpErr(403, tz("导出目录在导出过程中被替换，已取消写入"));
}

function assertOwnedTmpUnchanged(h, tmp, fd, tmpStat) {
  assertDirHandleUnchanged(h);
  const fdPath = readFdRealPathStrict(fd);
  let fdParentReal = "";
  try { fdParentReal = fs.realpathSync(path.dirname(fdPath)); }
  catch { throw exportHttpErr(403, tz("导出临时文件状态异常，已取消写入")); }
  if (fdParentReal !== h.realDir || path.basename(fdPath) !== path.basename(tmp)) {
    throw exportHttpErr(403, tz("导出临时文件状态异常，已取消写入"));
  }
  const curTmp = fs.lstatSync(tmp);
  if (curTmp.isSymbolicLink() || !curTmp.isFile() || curTmp.dev !== tmpStat.dev || curTmp.ino !== tmpStat.ino) {
    throw exportHttpErr(403, tz("导出临时文件状态异常，已取消写入"));
  }
}

/** 仅当目录与临时文件仍精确指向本次独占创建的同一 inode 时才删除，绝不误删被替换的新文件（R2-H05）。 */
function safeUnlinkOwnedTmp(h, tmp, tmpStat, createdTmp) {
  if (!createdTmp || !tmpStat || !h) return;
  try {
    const dirSt = fs.lstatSync(h.dir);
    if (dirSt.isSymbolicLink() || !dirSt.isDirectory() || dirSt.dev !== h.dirDev || dirSt.ino !== h.dirIno || fs.realpathSync(h.dir) !== h.realDir) {
      log(`bookmarks export 目录身份已变化，拒绝按旧路径清理临时文件: ${tmp}`);
      return;
    }
    const cur = fs.lstatSync(tmp);
    if (cur.isSymbolicLink() || !cur.isFile() || cur.dev !== tmpStat.dev || cur.ino !== tmpStat.ino) {
      log(`bookmarks export 临时文件身份已变化，拒绝删除替换文件: ${tmp}`);
      return;
    }
    fs.unlinkSync(tmp);
  } catch (e) {
    if (e?.code !== "ENOENT") log(`bookmarks export 安全清理临时文件跳过: ${e?.code || e?.message || e}`);
  }
}

function openOwnedTempFile(h, stamp) {
  const C = fs.constants;
  const tmp = path.join(h.dir, `.part-bookmarks-${stamp}-${process.pid}-${crypto.randomBytes(4).toString("hex")}`);
  const fd = fs.openSync(tmp, C.O_RDWR | C.O_CREAT | C.O_EXCL | (C.O_NOFOLLOW || 0), 0o600);
  const tmpStat = fs.fstatSync(fd);
  try {
    assertOwnedTmpUnchanged(h, tmp, fd, tmpStat);
    return { tmp, fd, tmpStat, createdTmp: true };
  } catch (e) {
    try { fs.closeSync(fd); } catch { /* 清理关闭 fd 忽略 */ }
    safeUnlinkOwnedTmp(h, tmp, tmpStat, true);
    throw e;
  }
}

function unescapeMountPath(raw) {
  return String(raw || "").replace(/\\([0-7]{3})/g, (_, oct) => String.fromCharCode(parseInt(oct, 8)));
}

/** 解析真实目录所在挂载点的文件系统类型（供无 python3 时判断是否允许调用 mv --no-copy，R3-H01）。 */
export function fsTypeOfPath(realDir, mountInfoText = null) {
  const norm = path.resolve(String(realDir || ""));
  let bestLen = -1;
  let bestType = "";
  const match = (mpRaw, fsTypeRaw) => {
    const mp = unescapeMountPath(mpRaw);
    if (!mp) return;
    const hit = mp === "/" ? norm.startsWith("/") : (norm === mp || norm.startsWith(mp + "/"));
    if (hit && mp.length >= bestLen) {
      bestLen = mp.length;
      bestType = String(fsTypeRaw || "").trim().toLowerCase();
    }
  };
  let info = mountInfoText;
  if (info == null) {
    try { info = fs.readFileSync("/proc/self/mountinfo", "utf8"); }
    catch { info = ""; }
  }
  if (info) {
    for (const line of info.split("\n")) {
      const sep = line.indexOf(" - ");
      if (sep < 0) continue;
      const left = line.slice(0, sep).split(" ");
      const right = line.slice(sep + 3).split(" ");
      if (left.length >= 5 && right.length >= 1) match(left[4], right[0]);
    }
    if (bestLen >= 0) return bestType;
  }
  try {
    const mounts = fs.readFileSync("/proc/mounts", "utf8");
    for (const line of mounts.split("\n")) {
      const parts = line.split(" ");
      if (parts.length >= 3) match(parts[1], parts[2]);
    }
  } catch { /* 非 Linux 平台无 /proc/mounts，返回空串按不支持处理 */ }
  return bestType;
}

function verifyMovedCandidate(h, fd, tmpStat, candidate) {
  const fdPath = readFdRealPathStrict(fd);
  const cur = fs.lstatSync(candidate);
  if (cur.isSymbolicLink() || !cur.isFile() || cur.dev !== tmpStat.dev || cur.ino !== tmpStat.ino
      || fs.realpathSync(path.dirname(fdPath)) !== h.realDir || path.basename(fdPath) !== path.basename(candidate)) {
    throw exportHttpErr(403, tz("导出临时文件状态异常，已取消写入"));
  }
  try { fs.fsyncSync(h.dirFd); } catch { /* Android FUSE 等可能不支持目录 fsync，忽略 */ }
  return { ok: true, file: candidate, moved: true };
}

/** 直调 Linux 内核 SYS_renameat2(RENAME_NOREPLACE)，严禁经 gnulib 静默退化为非原子 lstat+renameat（R3-H01）。 */
function tryRenameNoReplaceSyscall(h, tmp, fd, tmpStat, candidate) {
  if (process.platform !== "linux" && process.platform !== "android") return { ok: false, helperUnavailable: true };
  const pyBins = ["python3"];
  if (PREFIX) {
    const p = path.join(PREFIX, "bin", "python3");
    if (!pyBins.includes(p)) pyBins.push(p);
  }
  for (const bin of pyBins) {
    const res = spawnSync(bin, ["-c", PY_RENAME_NOREPLACE_CODE, tmp, candidate], {
      encoding: "utf8",
      env: { ...process.env, LC_ALL: "C", PYTHONDONTWRITEBYTECODE: "1" },
      timeout: 5000,
    });
    if (res.error) {
      if (res.error.code === "ENOENT") continue;
      return { ok: false, helperUnavailable: true };
    }
    if (res.status === 0) return verifyMovedCandidate(h, fd, tmpStat, candidate);
    if (res.status === 10) return { ok: false, exists: true };
    if (res.status === 11) {
      const errnoNum = Number(String(res.stdout || "").trim()) || 0;
      return { ok: false, unsupported: true, kernelRejected: true, errno: errnoNum };
    }
    if (res.status === 120) return { ok: false, helperUnavailable: true };
    return { ok: false, helperUnavailable: true };
  }
  return { ok: false, helperUnavailable: true };
}

/** 无 python3 时兜底调用 GNU mv --update=none-fail --no-copy -T：仅放行内核原生支持 RENAME_NOREPLACE 的文件系统（R3-H01）。 */
function tryRenameNoReplaceMv(h, tmp, fd, tmpStat, candidate) {
  const fsType = fsTypeOfPath(h.realDir);
  if (!NATIVE_RENAME_NOREPLACE_FS.has(fsType)) return { ok: false, unsupported: true };
  const res = spawnSync("mv", ["--update=none-fail", "--no-copy", "-T", "--", tmp, candidate], {
    encoding: "utf8",
    env: { ...process.env, LC_ALL: "C" },
    timeout: 5000,
  });
  if (res.error) return { ok: false, unsupported: true };
  if (res.status === 0) return verifyMovedCandidate(h, fd, tmpStat, candidate);
  const stderr = String(res.stderr || "");
  if (/\bnot replacing\b/i.test(stderr) || /File exists|EEXIST/i.test(stderr)) {
    return { ok: false, exists: true };
  }
  return { ok: false, unsupported: true };
}

function publishNoReplaceStrict(h, tmp, fd, tmpStat, stamp) {
  assertOwnedTmpUnchanged(h, tmp, fd, tmpStat);
  let canLink = true;
  let canSyscall = true;
  let canMvNoReplace = true;
  for (let i = 1; i < 100; i++) {
    const candidate = path.join(h.dir, `bookmarks-${stamp}${i > 1 ? `-${i}` : ""}.md`);
    if (canLink) {
      try {
        fs.linkSync(tmp, candidate);
        try { fs.fsyncSync(h.dirFd); } catch { /* Android FUSE 等可能不支持目录 fsync，忽略 */ }
        return { ok: true, file: candidate, moved: false };
      } catch (e) {
        if (e.code === "EEXIST") continue;
        if (HARDLINK_UNSUPPORTED_CODES.has(e.code)) canLink = false;
        else throw e;
      }
    }
    if (canSyscall) {
      assertOwnedTmpUnchanged(h, tmp, fd, tmpStat);
      const scRes = tryRenameNoReplaceSyscall(h, tmp, fd, tmpStat, candidate);
      if (scRes.ok) return scRes;
      if (scRes.exists) continue;
      canSyscall = false;
      // 内核明确拒绝 RENAME_NOREPLACE（EINVAL/ENOSYS/EOPNOTSUPP/EXDEV 等）时绝不再调 GNU mv，避免 gnulib 静默退化成 lstat+renameat
      if (scRes.kernelRejected) return { ok: false, unsupported: true };
    }
    if (canMvNoReplace) {
      assertOwnedTmpUnchanged(h, tmp, fd, tmpStat);
      const mvRes = tryRenameNoReplaceMv(h, tmp, fd, tmpStat, candidate);
      if (mvRes.ok) return mvRes;
      if (mvRes.exists) continue;
      canMvNoReplace = false;
    }
    return { ok: false, unsupported: true };
  }
  throw exportHttpErr(409, tz("导出目录里同名文件太多了"));
}

/** 共享目录不支持硬链接与 RENAME_NOREPLACE 时，从仍持有的已落盘 fd 复制到应用私有导出目录做真正原子防覆盖发布（R2-H05 / R3-H01）。 */
function publishFallbackToPrivateDir(srcFd, stamp) {
  const privH = openExportDirHandle(false);
  let priv = null;
  try {
    const srcSize = fs.fstatSync(srcFd).size;
    const privFree = freeExportBytes(privH.dir);
    if (privFree < MIN_FREE_EXPORT_BYTES || (Number.isFinite(privFree) && privFree - srcSize < (8 << 20))) {
      throw exportHttpErr(507, tz("存储空间不够了"));
    }
    priv = openOwnedTempFile(privH, stamp);
    const buf = Buffer.allocUnsafe(64 << 10);
    let readOff = 0;
    for (;;) {
      const n = fs.readSync(srcFd, buf, 0, buf.length, readOff);
      if (n <= 0) break;
      writeAllSync(priv.fd, n === buf.length ? buf : buf.subarray(0, n));
      readOff += n;
    }
    fs.fsyncSync(priv.fd);
    const pub = publishNoReplaceStrict(privH, priv.tmp, priv.fd, priv.tmpStat, stamp);
    if (!pub.ok) throw exportHttpErr(500, tz("导出目录不支持安全原子发布，已取消写入"));
    if (pub.moved) priv.publishedMoved = true;
    return pub.file;
  } finally {
    if (priv && priv.fd >= 0) { try { fs.closeSync(priv.fd); } catch { /* 清理关闭私有 fd 忽略 */ } priv.fd = -1; }
    if (priv && !priv.publishedMoved) safeUnlinkOwnedTmp(privH, priv.tmp, priv.tmpStat, priv.createdTmp);
    closeExportDirHandle(privH);
  }
}

/** 将选中书签按会话分组流式导出为完整正文 Markdown 文件（先写临时文件 fsync，再原子硬链发布；绝不覆写已有文件或误删替换文件）。 */
export async function exportBookmarksMarkdownList(picked, { lang = LAST_LANG } = {}) {
  if (!Array.isArray(picked) || !picked.length) throw exportHttpErr(400, tz("没有可导出的书签"));

  const h = openExportDirHandle(true);
  let stage = null;
  try {
    const freeBytes = freeExportBytes(h.dir);
    if (freeBytes < MIN_FREE_EXPORT_BYTES) throw exportHttpErr(507, tz("存储空间不够了"));
    const diskLimit = Number.isFinite(freeBytes) ? Math.max(0, freeBytes - (8 << 20)) : Infinity;
    const maxBytes = Math.min(MAX_TOTAL_EXPORT_BYTES, diskLimit);
    if (maxBytes < 4096) throw exportHttpErr(507, tz("存储空间不够了"));

    const stamp = new Date().toISOString().slice(0, 19).replace(/[-:]/g, "").replace("T", "-");
    stage = openOwnedTempFile(h, stamp);

    const t = (s) => tr(lang, s);
    const sep = (lang === "zh" || lang === "zh-Hant" || lang === "ja") ? "：" : ": ";
    const groups = new Map();
    for (const b of picked) {
      if (!groups.has(b.sid)) groups.set(b.sid, []);
      groups.get(b.sid).push(b);
    }

    let written = 0, truncatedItems = 0, excerptOnlyCount = 0;
    const appendChunk = (str) => {
      const buf = Buffer.from(str, "utf8");
      if (written + buf.length > maxBytes) {
        if (diskLimit < MAX_TOTAL_EXPORT_BYTES) {
          throw exportHttpErr(507, tz("存储空间不够了，请清理空间或减少勾选数量后重试"));
        }
        throw exportHttpErr(413, tz("导出内容超过 32 MB 上限，请减少勾选数量分批导出"));
      }
      writeAllSync(stage.fd, buf);
      written += buf.length;
    };

    appendChunk(
      `# ${t(tz("书签导出"))}\n\n- ${t(tz("导出时间"))}${sep}${formatExportTime(Date.now())}\n- ${t(tz("书签数量"))}${sep}${picked.length}\n`,
    );

    for (const [sid, list] of groups.entries()) {
      const found = findSessionFile(sid);
      let title = NAMES[sid] || "";
      if (!title && found) {
        try { title = peekSession(found.file).title || ""; }
        catch (e) { log(`bookmarks export peekSession 失败 (${sid}): ${e?.message || e}`); }
      }
      if (!title || title === "(无标题)") title = t(tz("（无标题）"));
      appendChunk(`\n---\n\n## ${title.replace(/\r?\n/g, " ").trim()}\n`);
      for (let i = 0; i < list.length; i++) {
        const b = list[i];
        const roleLabel = b.role === "user" ? t(tz("提问")) : t(tz("回复"));
        const ts = formatExportTime(b.at);
        const full = await readFullBookmarkConsistent(sid, b);
        let safeBody;
        if (full.text) {
          safeBody = closeUnclosedFence(full.text);
          if (full.truncated) {
            truncatedItems++;
            safeBody += `\n\n${t(tz("（单条正文超过 512 KB，仅导出前 512 KB）"))}`;
          }
        } else {
          excerptOnlyCount++;
          safeBody = `${closeUnclosedFence(b.excerpt || "…")}\n\n${t(tz("（原消息正文已不在会话记录中，仅导出书签摘录）"))}`;
        }
        appendChunk(`\n### ${i + 1}. ${roleLabel}${ts ? ` · ${ts}` : ""}\n\n${safeBody}\n`);
      }
    }

    fs.fsyncSync(stage.fd);
    let file = "";
    let shared = h.useShared;
    const pub = publishNoReplaceStrict(h, stage.tmp, stage.fd, stage.tmpStat, stamp);
    if (pub.ok) {
      file = pub.file;
      if (pub.moved) stage.publishedMoved = true;
    } else if (h.useShared) {
      file = publishFallbackToPrivateDir(stage.fd, stamp);
      shared = false;
    } else {
      throw exportHttpErr(500, tz("导出目录不支持安全原子发布，已取消写入"));
    }
    return {
      file,
      count: picked.length,
      bytes: written,
      shared,
      ...(truncatedItems ? { truncatedItems } : {}),
      ...(excerptOnlyCount ? { excerptOnlyCount } : {}),
    };
  } finally {
    if (stage && stage.fd >= 0) { try { fs.closeSync(stage.fd); } catch { /* 清理关闭 fd 忽略 */ } stage.fd = -1; }
    if (stage && !stage.publishedMoved) safeUnlinkOwnedTmp(h, stage.tmp, stage.tmpStat, stage.createdTmp);
    closeExportDirHandle(h);
  }
}
