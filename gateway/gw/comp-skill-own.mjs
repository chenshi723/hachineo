// ─────────────────────────────────────────────────────────────────────
//  comp-skill-own.mjs —— 组件技能目录所有权校验与无损卸载（L0）
//
//  安全不变量（Stage 4.2 P0-5）：
//    · 绝不递归删除任何无归属标记、归属不匹配、软链或标记不可读的技能目录（含下线组件升级清理）
//    · 即使目录归属本组件，也仅删除组件清单内记录的文件与归属标记，并用 rmdir 自底向上清理空目录，
//      绝不误删用户在技能目录内手工新增的文件。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

export const SKILL_OWNER = ".cccodroid-component";
export const SKILL_FILES_MANIFEST = ".cccodroid-component-files.json";
export const MAX_SKILL_COPY_DEPTH = 32;

const O_NOFOLLOW = fs.constants.O_NOFOLLOW || 0;
const safeRel = (r) => typeof r === "string" && r.length > 0 && !r.includes("\0") && !r.startsWith("/") && !r.includes("\\") && !r.split("/").includes("..") && !r.split("/").includes(".") && !r.split("/").includes("");
const sha256Buf = (buf) => crypto.createHash("sha256").update(buf).digest("hex");

/** 严格读取技能目录归属标记（软链、非普通文件、不可读一律视作无归属） */
export function readSkillOwnerStrict(dir) {
  try {
    const dst = fs.lstatSync(dir);
    if (dst.isSymbolicLink() || !dst.isDirectory()) return { ok: false, owner: "" };
    const mf = path.join(dir, SKILL_OWNER);
    const st = fs.lstatSync(mf);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > 512) return { ok: false, owner: "" };
    const owner = fs.readFileSync(mf, "utf8").trim();
    return owner ? { ok: true, owner } : { ok: false, owner: "" };
  } catch {
    return { ok: false, owner: "" };
  }
}

/** 逐级校验相对路径（拒绝每级祖先软链、叶软链与越界逃逸），返回受信绝对路径与 stat */
export function resolveSafeChildPath(rootDir, rel) {
  if (!safeRel(rel)) return { ok: false, status: "blocked", reason: "unsafe_rel" };
  let rootReal = "";
  try {
    const rst = fs.lstatSync(rootDir);
    if (rst.isSymbolicLink() || !rst.isDirectory()) return { ok: false, status: "blocked", reason: "root_not_dir" };
    rootReal = fs.realpathSync(rootDir);
  } catch (err) {
    if (err?.code === "ENOENT" || err?.code === "ENOTDIR") return { ok: false, status: "missing" };
    return { ok: false, status: "error", code: String(err?.code || err?.message || err) };
  }
  const segs = rel.split("/");
  let cur = rootDir;
  for (let i = 0; i < segs.length; i++) {
    cur = path.join(cur, segs[i]);
    const isLeaf = i === segs.length - 1;
    let st;
    try {
      st = fs.lstatSync(cur, { bigint: true });
    } catch (err) {
      if (err?.code === "ENOENT" || err?.code === "ENOTDIR") return { ok: false, status: "missing" };
      return { ok: false, status: "error", code: String(err?.code || err?.message || err) };
    }
    if (st.isSymbolicLink()) return { ok: false, status: "blocked", reason: isLeaf ? "symlink_leaf" : "symlink_ancestor" };
    if (!isLeaf) {
      if (!st.isDirectory()) return { ok: false, status: "blocked", reason: "non_dir_ancestor" };
    } else if (!st.isFile()) {
      return { ok: false, status: "blocked", reason: "not_regular_file" };
    }
    if (isLeaf) {
      let parentReal = "";
      try { parentReal = fs.realpathSync(path.dirname(cur)); } catch (err) {
        return { ok: false, status: "error", code: String(err?.code || err?.message || err) };
      }
      if (parentReal !== rootReal && !parentReal.startsWith(rootReal + path.sep)) {
        return { ok: false, status: "blocked", reason: "outside_root" };
      }
      return { ok: true, full: cur, rootReal, stat: st };
    }
  }
  return { ok: false, status: "blocked", reason: "empty_path" };
}

/** O_NOFOLLOW 打开并读取受信子文件快照（含 sha256 与 dev/ino/size/mtimeNs） */
export function readSafeFileSnapshot(rootDir, rel) {
  const r = resolveSafeChildPath(rootDir, rel);
  if (!r.ok) return r;
  let fd = -1;
  try {
    fd = fs.openSync(r.full, fs.constants.O_RDONLY | O_NOFOLLOW);
    const fst = fs.fstatSync(fd, { bigint: true });
    if (!fst.isFile() || fst.dev !== r.stat.dev || fst.ino !== r.stat.ino) {
      return { ok: false, status: "blocked", reason: "identity_changed" };
    }
    const buf = fs.readFileSync(fd);
    return {
      ok: true,
      full: r.full,
      buf,
      sha256: sha256Buf(buf),
      dev: fst.dev,
      ino: fst.ino,
      size: fst.size,
      mtimeNs: fst.mtimeNs,
    };
  } catch (err) {
    if (err?.code === "ENOENT" || err?.code === "ENOTDIR") return { ok: false, status: "missing" };
    if (err?.code === "ELOOP") return { ok: false, status: "blocked", reason: "symlink_leaf" };
    return { ok: false, status: "error", code: String(err?.code || err?.message || err) };
  } finally {
    if (fd >= 0) try { fs.closeSync(fd); } catch { /* 释放只读快照句柄 */ }
  }
}

function safeUnlinkChild(rootDir, rel, expectedSnapshot = null) {
  const r = resolveSafeChildPath(rootDir, rel);
  if (!r.ok) {
    if (r.status === "missing") return { status: "missing", rel };
    if (r.status === "blocked") return { status: "blocked", reason: r.reason, rel };
    return { status: "error", error: r.code || "stat_failed", rel };
  }
  if (expectedSnapshot) {
    const snap = readSafeFileSnapshot(rootDir, rel);
    if (!snap.ok) {
      if (snap.status === "missing") return { status: "missing", rel };
      return { status: snap.status === "blocked" ? "blocked" : "error", error: snap.reason || snap.code || "read_failed", rel };
    }
    const hashOk = snap.sha256 === expectedSnapshot.sha256;
    const idOk = !expectedSnapshot.strictIdentity
      || (snap.dev === expectedSnapshot.dev && snap.ino === expectedSnapshot.ino && snap.size === expectedSnapshot.size && snap.mtimeNs === expectedSnapshot.mtimeNs);
    if (!hashOk || !idOk) return { status: "changed", rel };
  }
  // 紧邻删除前复核每级祖先与真实父目录边界，防中间目录软链逃逸
  const recheck = resolveSafeChildPath(rootDir, rel);
  if (!recheck.ok) {
    if (recheck.status === "missing") return { status: "missing", rel };
    return { status: recheck.status === "blocked" ? "blocked" : "error", error: recheck.reason || recheck.code || "recheck_failed", rel };
  }
  try {
    fs.unlinkSync(recheck.full);
    return { status: "removed", rel };
  } catch (err) {
    if (err?.code === "ENOENT") return { status: "missing", rel };
    return { status: "error", error: String(err?.code || err?.message || err), rel };
  }
}

function safeRmdirEmptyChild(rootDir, relDir) {
  if (!safeRel(relDir)) return;
  let rootReal = "";
  try {
    const rst = fs.lstatSync(rootDir);
    if (rst.isSymbolicLink() || !rst.isDirectory()) return;
    rootReal = fs.realpathSync(rootDir);
  } catch { /* 根目录不存在或不可访问时跳过空目录清理 */ return; }
  let cur = rootDir;
  for (const seg of relDir.split("/")) {
    cur = path.join(cur, seg);
    try {
      const st = fs.lstatSync(cur);
      if (st.isSymbolicLink() || !st.isDirectory()) return;
    } catch { /* 目录已不存在时跳过 */ return; }
  }
  try {
    const curReal = fs.realpathSync(cur);
    if (curReal !== rootReal && !curReal.startsWith(rootReal + path.sep)) return;
    fs.rmdirSync(cur);
  } catch { /* 子目录非空或已删除则保留 */ }
}

/** 递归拷贝技能文件（拒绝软链，超深或不可读明确报错，绝不静默跳过普通文件） */
export function copySkillDirNoLink(from, to, relBase = "", depth = 0, outFiles = [], meta = null) {
  if (depth > MAX_SKILL_COPY_DEPTH) throw new Error(`skill_dir_too_deep:${relBase || from}`);
  const rootSt = fs.lstatSync(from);
  if (rootSt.isSymbolicLink() || !rootSt.isDirectory()) throw new Error(`skill_source_not_dir:${relBase || from}`);
  fs.mkdirSync(to, { recursive: true });
  for (const e of fs.readdirSync(from, { withFileTypes: true })) {
    const s = path.join(from, e.name), d = path.join(to, e.name);
    const rel = relBase ? `${relBase}/${e.name}` : e.name;
    const st = fs.lstatSync(s, { bigint: true });
    if (st.isSymbolicLink()) {
      if (meta && Array.isArray(meta.skippedSymlinks)) meta.skippedSymlinks.push(rel);
      continue;
    }
    if (st.isDirectory()) {
      copySkillDirNoLink(s, d, rel, depth + 1, outFiles, meta);
    } else if (st.isFile()) {
      let fd = -1;
      try {
        fd = fs.openSync(s, fs.constants.O_RDONLY | O_NOFOLLOW);
        const fst = fs.fstatSync(fd, { bigint: true });
        if (!fst.isFile() || fst.dev !== st.dev || fst.ino !== st.ino) {
          throw new Error(`skill_source_changed:${rel}`);
        }
        const buf = fs.readFileSync(fd);
        fs.writeFileSync(d, buf);
        if (meta && meta.snapshots instanceof Map) {
          meta.snapshots.set(rel, {
            sha256: sha256Buf(buf),
            dev: fst.dev,
            ino: fst.ino,
            size: fst.size,
            mtimeNs: fst.mtimeNs,
          });
        }
        outFiles.push(rel);
      } finally {
        if (fd >= 0) try { fs.closeSync(fd); } catch { /* 释放拷贝源只读句柄 */ }
      }
    }
  }
  return outFiles;
}

/** 写入组件归属标记与受管文件清单 */
export function writeSkillOwnershipFiles(stageDir, id, relFiles) {
  fs.writeFileSync(path.join(stageDir, SKILL_OWNER), id + "\n");
  const clean = [...new Set((Array.isArray(relFiles) ? relFiles : []).filter(safeRel))];
  fs.writeFileSync(path.join(stageDir, SKILL_FILES_MANIFEST), JSON.stringify({ owner: id, files: clean }) + "\n");
  return clean;
}

export function readOwnedFileList(dir, id, rec) {
  try {
    const fp = path.join(dir, SKILL_FILES_MANIFEST);
    const st = fs.lstatSync(fp);
    if (!st.isSymbolicLink() && st.isFile() && st.size > 0 && st.size <= 262144) {
      const j = JSON.parse(fs.readFileSync(fp, "utf8"));
      if (j && j.owner === id && Array.isArray(j.files)) return [...new Set(j.files.filter(safeRel))];
    }
  } catch { /* 旧版未写清单，降级检查 rec.skillFiles 或仅删 SKILL.md */ }
  if (Array.isArray(rec?.skillFiles) && rec.skillFiles.length) return [...new Set(rec.skillFiles.filter(safeRel))];
  return ["SKILL.md"];
}

const SKILL_FRONTMATTER_RE = /^\uFEFF?---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/;
const hasValidSkillFrontmatter = (buf) => {
  const m = SKILL_FRONTMATTER_RE.exec(buf.toString("utf8"));
  return Boolean(m && /^name:\s*\S+/m.test(m[1]));
};

/** 核验迁移目标完整性：同归属 + SKILL.md 可读完整 + 源受管文件全存在、可读、无软链逃逸且无截断/哈希失配 */
export function verifyMigratedSkillDir(src, dst, id, rec = null, expectedSnapshots = null) {
  const dstOwn = readSkillOwnerStrict(dst);
  if (!dstOwn.ok || dstOwn.owner !== id) return { ok: false, reason: "target_unowned_or_mismatch" };
  const dstSkillMd = readSafeFileSnapshot(dst, "SKILL.md");
  if (!dstSkillMd.ok || dstSkillMd.size <= 0n) {
    return { ok: false, reason: "target_missing_skill_md", missingInDst: ["SKILL.md"] };
  }
  const prevOwned = readOwnedFileList(src, id, rec);
  const checkSet = [...new Set([...prevOwned, "SKILL.md"])];
  const prevSet = new Set(prevOwned);
  const verifiedFiles = [];
  const verifiedSnapshots = new Map();
  const missingInDst = [];
  const blockedInSrc = [];
  for (const rel of checkSet) {
    const sSnap = readSafeFileSnapshot(src, rel);
    if (!sSnap.ok) {
      if (sSnap.status === "missing") continue;
      if (sSnap.status === "blocked") { blockedInSrc.push({ rel, reason: sSnap.reason }); continue; }
      return { ok: false, reason: "source_unreadable", rel, code: sSnap.code };
    }
    const dSnap = readSafeFileSnapshot(dst, rel);
    if (!dSnap.ok) {
      if (dSnap.status === "missing") { missingInDst.push(rel); continue; }
      return { ok: false, reason: "target_invalid_file", rel, detail: dSnap.reason || dSnap.code };
    }
    if (sSnap.size > 0n && dSnap.size === 0n) {
      return { ok: false, reason: "target_truncated_file", rel };
    }
    if (rel === "SKILL.md" && hasValidSkillFrontmatter(sSnap.buf) && !hasValidSkillFrontmatter(dSnap.buf)) {
      return { ok: false, reason: "target_invalid_skill_md", rel };
    }
    if (expectedSnapshots instanceof Map && expectedSnapshots.has(rel)) {
      const expSha = expectedSnapshots.get(rel).sha256;
      if (dSnap.sha256 !== expSha || sSnap.sha256 !== expSha) {
        return { ok: false, reason: "target_hash_mismatch", rel };
      }
    }
    if (prevSet.has(rel)) {
      verifiedFiles.push(rel);
      verifiedSnapshots.set(rel, sSnap);
    }
  }
  if (blockedInSrc.length) {
    return { ok: false, reason: "source_symlink_in_managed_path", blockedInSrc, failedFiles: blockedInSrc.map((x) => x.rel) };
  }
  if (missingInDst.length) {
    return { ok: false, reason: "target_missing_managed_files", missingInDst };
  }
  return { ok: true, verifiedFiles, verifiedSnapshots };
}

/** 目标残缺但同归属时无覆盖补齐缺失的受管文件（仅 wx 写入，绝不覆盖目标已有文件） */
export function backfillMissingManagedFiles(src, dst, id, rec = null) {
  const dstOwn = readSkillOwnerStrict(dst);
  if (!dstOwn.ok || dstOwn.owner !== id) return { ok: false, reason: "target_unowned_or_mismatch" };
  const prevOwned = readOwnedFileList(src, id, rec);
  const needSet = [...new Set([...prevOwned, "SKILL.md"])];
  const added = [];
  for (const rel of needSet) {
    const sSnap = readSafeFileSnapshot(src, rel);
    if (!sSnap.ok) {
      if (sSnap.status === "missing") continue;
      return { ok: false, reason: sSnap.status === "blocked" ? "source_symlink_in_managed_path" : "source_unreadable", rel };
    }
    const dChk = resolveSafeChildPath(dst, rel);
    if (dChk.ok) continue;
    if (dChk.status !== "missing") return { ok: false, reason: "target_invalid_file", rel, detail: dChk.reason || dChk.code };
    // 确保目标父目录每级都不是软链再安全建目录并 wx 写入
    const segs = rel.split("/");
    let cur = dst;
    for (let i = 0; i < segs.length - 1; i++) {
      cur = path.join(cur, segs[i]);
      try {
        const st = fs.lstatSync(cur);
        if (st.isSymbolicLink() || !st.isDirectory()) return { ok: false, reason: "target_symlink_ancestor", rel };
      } catch (err) {
        if (err?.code === "ENOENT") fs.mkdirSync(cur);
        else return { ok: false, reason: "target_mkdir_failed", rel, code: err?.code };
      }
    }
    try {
      fs.writeFileSync(path.join(dst, ...segs), sSnap.buf, { flag: "wx" });
      added.push(rel);
    } catch (err) {
      if (err?.code !== "EEXIST") return { ok: false, reason: "target_write_failed", rel, code: err?.code };
    }
  }
  if (added.length) {
    const existingList = readOwnedFileList(dst, id, rec);
    writeSkillOwnershipFiles(dst, id, [...existingList, ...added]);
  }
  return verifyMigratedSkillDir(src, dst, id, rec);
}

/** 安全迁移组件归属技能目录：
 *  - 默认仅发布并核验，不自动破坏性删除源目录（cleanupSource=false）；
 *  - 非受管用户文件默认只复制、不删除原件（removeUnmanaged=false），避免外部编辑器并发写丢数据；
 *  - 任何受管路径存在软链祖先/超深/不可读/核验不通过/删除报错一律失败并保留原件与归属标记。 */
export function migrateOwnedSkillDir(src, dst, id, rec = null, opts = {}) {
  const cleanupSource = Boolean(opts?.cleanupSource === true);
  const removeUnmanaged = Boolean(opts?.removeUnmanaged === true);
  const own = readSkillOwnerStrict(src);
  if (!own.ok || own.owner !== id) return { migrated: false, state: "skipped", reason: "unowned_or_mismatch" };
  const prevOwnedList = readOwnedFileList(src, id, rec);
  const prevOwned = new Set(prevOwnedList);
  // 拷贝前先核查全部受管路径在源目录中不存在软链逃逸或不可读
  const blockedBefore = [];
  for (const rel of prevOwnedList) {
    const chk = resolveSafeChildPath(src, rel);
    if (!chk.ok && chk.status !== "missing") {
      blockedBefore.push({ rel, reason: chk.reason || chk.code || chk.status });
    }
  }
  if (blockedBefore.length) {
    return {
      migrated: false,
      state: "conflict",
      reason: blockedBefore.some((x) => String(x.reason).includes("symlink")) ? "symlink_in_managed_path" : "source_unreadable",
      failedFiles: blockedBefore.map((x) => x.rel),
    };
  }
  const dstRoot = path.dirname(dst);
  fs.mkdirSync(dstRoot, { recursive: true });
  const stage = path.join(dstRoot, `.migrate-${id}-${process.pid}-${crypto.randomBytes(4).toString("hex")}`);
  let published = false;
  try {
    const copyMeta = { snapshots: new Map(), skippedSymlinks: [] };
    const rawFiles = copySkillDirNoLink(src, stage, "", 0, [], copyMeta)
      .filter((rel) => rel !== SKILL_OWNER && rel !== SKILL_FILES_MANIFEST);
    const ownedFiles = rawFiles.filter((rel) => prevOwned.has(rel));
    const skillFiles = writeSkillOwnershipFiles(stage, id, ownedFiles);
    // 发布换名前先对暂存目录做完整核验（含 SKILL.md 非空与哈希），避免把残缺目录发布为同归属目标
    const preVer = verifyMigratedSkillDir(src, stage, id, rec, copyMeta.snapshots);
    if (!preVer.ok) {
      try { fs.rmSync(stage, { recursive: true, force: true }); } catch { /* 清理未通过核验的暂存目录 */ }
      return {
        migrated: false,
        published: false,
        state: "conflict",
        reason: preVer.reason,
        skillFiles,
        failedFiles: preVer.failedFiles || preVer.missingInDst || (preVer.rel ? [preVer.rel] : []),
      };
    }
    fs.renameSync(stage, dst);
    published = true;
    const ver = verifyMigratedSkillDir(src, dst, id, rec, copyMeta.snapshots);
    if (!ver.ok) {
      return {
        migrated: false,
        published: true,
        state: "pending_verify",
        reason: ver.reason,
        skillFiles,
        failedFiles: ver.failedFiles || ver.missingInDst || [],
      };
    }
    if (!cleanupSource) {
      return {
        migrated: true,
        published: true,
        state: "verified",
        cleanedSource: false,
        skillFiles,
        failedFiles: [],
        conflicts: [],
      };
    }
    const rm = removeOwnedSkillDir(src, id, rec, {
      onlyFiles: ver.verifiedFiles,
      expectedSnapshots: copyMeta.snapshots,
    });
    if (!rm.ok) {
      return {
        migrated: false,
        published: true,
        state: "cleanup_failed",
        cleanedSource: false,
        skillFiles,
        failedFiles: rm.failedFiles || [],
        reason: rm.reason || "cleanup_failed",
      };
    }
    const conflicts = [];
    if (removeUnmanaged) {
      const userCopied = rawFiles.filter((rel) => !prevOwned.has(rel));
      const dirs = new Set();
      for (const rel of userCopied) {
        const snap = copyMeta.snapshots.get(rel);
        const dstSnap = readSafeFileSnapshot(dst, rel);
        if (!snap || !dstSnap.ok || dstSnap.sha256 !== snap.sha256) {
          conflicts.push({ rel, reason: "target_mismatch" });
          continue;
        }
        const ur = safeUnlinkChild(src, rel, { ...snap, strictIdentity: true });
        if (ur.status === "changed" || ur.status === "blocked" || ur.status === "error") {
          conflicts.push({ rel, reason: ur.status === "changed" ? "source_modified_after_copy" : (ur.reason || ur.error || ur.status) });
          continue;
        }
        for (let d = path.dirname(rel); d && d !== "."; d = path.dirname(d)) dirs.add(d);
      }
      for (const d of [...dirs].sort((a, b) => b.length - a.length)) safeRmdirEmptyChild(src, d);
      try { fs.rmdirSync(src); } catch { /* 仍有未迁出或冲突项时保留旧目录 */ }
    }
    return {
      migrated: true,
      published: true,
      state: "cleaned",
      cleanedSource: true,
      skillFiles,
      failedFiles: [],
      conflicts,
    };
  } catch (e) {
    if (!published) {
      try { fs.rmSync(stage, { recursive: true, force: true }); } catch { /* 清理迁移暂存目录失败忽略 */ }
    }
    throw e;
  }
}

/** 安全卸载组件归属技能目录：仅删除本组件拥有且每级祖先非软链的文件；任意受管删除失败不删归属标记并上报失败 */
export function removeOwnedSkillDir(dir, id, rec = null, opts = {}) {
  const own = readSkillOwnerStrict(dir);
  if (!own.ok || own.owner !== id) {
    return { ok: true, removed: false, skipped: true, reason: own.owner ? "owner_mismatch" : "unowned_or_unreadable", failedFiles: [] };
  }
  const files = Array.isArray(opts?.onlyFiles) ? [...new Set(opts.onlyFiles.filter(safeRel))] : readOwnedFileList(dir, id, rec);
  const expectedSnapshots = opts?.expectedSnapshots instanceof Map ? opts.expectedSnapshots : null;
  const dirs = new Set();
  const failedFiles = [];
  let removedCount = 0;
  for (const rel of files) {
    if (!safeRel(rel)) continue;
    const snap = expectedSnapshots ? expectedSnapshots.get(rel) : null;
    const ur = safeUnlinkChild(dir, rel, snap ? { ...snap, strictIdentity: true } : null);
    if (ur.status === "removed") removedCount++;
    else if (ur.status !== "missing") failedFiles.push({ rel, status: ur.status, reason: ur.reason || ur.error || ur.status });
    for (let d = path.dirname(rel); d && d !== "."; d = path.dirname(d)) dirs.add(d);
  }
  if (failedFiles.length > 0) {
    return {
      ok: false,
      removed: false,
      skipped: false,
      keptUserFiles: true,
      removedCount,
      failedFiles,
      reason: "cleanup_failed",
    };
  }
  for (const metaFile of [SKILL_FILES_MANIFEST, SKILL_OWNER]) {
    const mr = safeUnlinkChild(dir, metaFile);
    if (mr.status === "removed") removedCount++;
    else if (mr.status !== "missing") failedFiles.push({ rel: metaFile, status: mr.status, reason: mr.reason || mr.error || mr.status });
  }
  if (failedFiles.length > 0) {
    return {
      ok: false,
      removed: false,
      skipped: false,
      keptUserFiles: true,
      removedCount,
      failedFiles,
      reason: "marker_remove_failed",
    };
  }
  for (const d of [...dirs].sort((a, b) => b.length - a.length)) safeRmdirEmptyChild(dir, d);
  let dirRemoved = false;
  try { fs.rmdirSync(dir); dirRemoved = true; } catch { /* 目录仍有用户新增文件，保留目录 */ }
  return { ok: true, removed: dirRemoved, skipped: false, keptUserFiles: !dirRemoved, removedCount, failedFiles: [] };
}

/** 单组件遗留技能迁移/对账统一状态机：已存在同归属目标先核验并按需无覆盖补齐，默认不自动删源 */
export function reconcileLegacySkillDir(src, dst, id, rec, opts = {}) {
  const cleanupSource = Boolean(opts?.cleanupSource === true);
  let dstExists = false;
  try { fs.lstatSync(dst); dstExists = true; } catch { /* 目标目录尚不存在 */ }
  if (dstExists) {
    if (readSkillOwnerStrict(dst).owner !== id) {
      return { action: "skipped", state: "conflict", reason: "target_owned_by_other", touched: [] };
    }
    let ver = verifyMigratedSkillDir(src, dst, id, rec);
    let backfilled = false;
    if (!ver.ok && (ver.reason === "target_missing_managed_files" || ver.reason === "target_missing_skill_md")) {
      ver = backfillMissingManagedFiles(src, dst, id, rec);
      backfilled = ver.ok;
    }
    if (!ver.ok) {
      return { action: "failed", state: "conflict", reason: ver.reason, failedFiles: ver.failedFiles || ver.missingInDst || [], touched: [] };
    }
    if (!cleanupSource) {
      return { action: "verified", state: "verified", backfilled, touched: backfilled ? [dst] : [] };
    }
    const rm = removeOwnedSkillDir(src, id, rec, { onlyFiles: ver.verifiedFiles, expectedSnapshots: ver.verifiedSnapshots });
    if (!rm.ok) {
      return { action: "failed", state: "cleanup_failed", reason: rm.reason, failedFiles: rm.failedFiles || [], touched: backfilled ? [dst] : [] };
    }
    return { action: rm.skipped ? "verified" : "cleaned", state: rm.skipped ? "verified" : "cleaned", touched: rm.skipped ? (backfilled ? [dst] : []) : (backfilled ? [src, dst] : [src]) };
  }
  const mig = migrateOwnedSkillDir(src, dst, id, rec, {
    cleanupSource,
    removeUnmanaged: Boolean(opts?.removeUnmanaged === true),
  });
  if (!mig.migrated) {
    const failed = mig.state === "conflict" || mig.state === "pending_verify" || mig.state === "cleanup_failed";
    return { action: failed ? "failed" : "skipped", state: mig.state || "skipped", reason: mig.reason || "", published: Boolean(mig.published), skillFiles: mig.skillFiles, failedFiles: mig.failedFiles || [], touched: mig.published ? [dst] : [] };
  }
  return { action: "migrated", state: mig.state, skillFiles: mig.skillFiles, touched: mig.cleanedSource ? [src, dst] : [dst], conflicts: mig.conflicts || [] };
}
