// ─────────────────────────────────────────────────────────────────────
//  codex-dir-migrate.mjs —— Codex 共享目录无损合并、SQLite 迁移与 OAuth 新旧判定（L1）
//
//  核心不变量：
//    · linkSharedDir 递归合并同名子目录、SHA-256 去重、绝不 rmSync 真实目录、
//      绝不对软链调用 renameSync（规避 Flyme bb_inode_rename 死锁）、软链失败 fail-closed。
//    · migrateLegacySqliteIfNeeded 在独占迁移锁下校验源/目标全部 SQLite 伴随日志
//      （-wal/-shm/-journal/-wal2），严格区分不存在与不可读/竞争/多旧库冲突，
//      通过 SQLite 只读事务快照（VACUUM INTO + quick_check + fsync + 原子替换）
//      避免裸复制带入未提交事务页。
//    · isShardAuthStrictlyNewer 仅在分片凭据严格更新于全局凭据时允许回写。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { DatabaseSync } from "node:sqlite";
import { log } from "./config.mjs";
import { isSameDirOrAlias } from "./codex-pool-helpers.mjs";

const MAX_MERGE_DEPTH = 12;
const STATE_SQLITE_RE = /^state_\d+\.sqlite$/;
const STATE_SIDECAR_RE = /^state_\d+\.sqlite-(?:wal|shm|journal|wal2)$/;
const ALL_SIDECAR_SUFFIXES = ["-wal", "-shm", "-journal", "-wal2"];
const IGNORABLE_FSYNC_CODES = new Set(["ERR_ACCESS_DENIED", "EINVAL", "EBADF", "EISDIR", "ENOTSUP", "EPERM"]);

function sha256File(filePath) {
  const h = crypto.createHash("sha256");
  const fd = fs.openSync(filePath, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0));
  try {
    const buf = Buffer.allocUnsafe(65536);
    for (;;) {
      const n = fs.readSync(fd, buf, 0, buf.length, null);
      if (n <= 0) break;
      h.update(n === buf.length ? buf : buf.subarray(0, n));
    }
  } finally {
    fs.closeSync(fd);
  }
  return h.digest("hex");
}

function lstatOrNull(p) {
  try { return fs.lstatSync(p); }
  catch (err) { if (err?.code === "ENOENT") return null; throw err; }
}

function mergeDirInto(fromDir, toDir, depth = 0) {
  if (depth > MAX_MERGE_DEPTH) return;
  fs.mkdirSync(toDir, { recursive: true, mode: 0o700 });
  for (const ent of fs.readdirSync(fromDir, { withFileTypes: true })) {
    const from = path.join(fromDir, ent.name);
    const to = path.join(toDir, ent.name);
    const toSt = lstatOrNull(to);
    if (ent.isSymbolicLink()) {
      // 规避 Flyme 内核 bb_inode_rename 对软链接重命名的死锁：只重建软链，绝不对软链调用 renameSync
      if (!toSt) {
        try { fs.symlinkSync(fs.readlinkSync(from), to); }
        catch { /* 目标软链重建失败时保留在原目录备份中 */ }
      }
      continue;
    }
    if (ent.isDirectory()) {
      if (!toSt) {
        fs.mkdirSync(to, { recursive: true, mode: 0o700 });
        mergeDirInto(from, to, depth + 1);
      } else if (!toSt.isSymbolicLink() && toSt.isDirectory()) {
        mergeDirInto(from, to, depth + 1);
      } else {
        log(`[codex-pool] 共享目录合并遇到同名类型冲突，旧内容已保留在备份目录: ${from}`);
      }
      continue;
    }
    if (ent.isFile()) {
      if (!toSt) {
        try { fs.copyFileSync(from, to, fs.constants.COPYFILE_EXCL); }
        catch (err) {
          if (err?.code !== "EEXIST") throw err;
        }
      } else if (!toSt.isSymbolicLink() && toSt.isFile()) {
        try {
          if (sha256File(from) !== sha256File(to)) {
            log(`[codex-pool] 共享目录合并发现同名异值文件，已保留双方于目标与备份目录: ${ent.name}`);
          }
        } catch { /* 校验冲突文件哈希异常时保留备份目录原件 */ }
      }
    }
  }
}

function moveAsideToBackup(targetPath) {
  for (let i = 0; i < 8; i++) {
    const backup = `${targetPath}.backup-${Date.now()}-${crypto.randomBytes(3).toString("hex")}`;
    if (lstatOrNull(backup)) continue;
    fs.renameSync(targetPath, backup);
    return backup;
  }
  throw new Error(`unable to allocate backup path for ${targetPath}`);
}

/** 将分片共享子目录无损合并并软链至全局目录（绝不 rmSync 真实目录，软链失败 fail-closed 抛出） */
export function linkSharedDir(srcDir, dstLink) {
  if (isSameDirOrAlias(srcDir, dstLink)) return;
  fs.mkdirSync(srcDir, { recursive: true, mode: 0o700 });
  const st = lstatOrNull(dstLink);
  if (st) {
    if (st.isSymbolicLink()) {
      const rawTarget = fs.readlinkSync(dstLink);
      const absTarget = path.resolve(path.dirname(dstLink), rawTarget);
      if (rawTarget === srcDir || isSameDirOrAlias(absTarget, srcDir)) return;
      fs.unlinkSync(dstLink);
    } else if (st.isDirectory()) {
      mergeDirInto(dstLink, srcDir, 0);
      moveAsideToBackup(dstLink);
    } else {
      moveAsideToBackup(dstLink);
    }
  }
  try {
    fs.symlinkSync(srcDir, dstLink, "dir");
  } catch (err) {
    log(`[codex-pool] 共享目录软链失败 (${dstLink} -> ${srcDir}): ${err?.message || err}`);
    throw err;
  }
}

function verifyTargetSqliteQuickCheck(fp) {
  let ro = null;
  try {
    ro = new DatabaseSync(fp, { readOnly: true });
    ro.exec("PRAGMA busy_timeout = 0;");
    const qc = ro.prepare("PRAGMA quick_check(1)").all();
    return qc.length > 0 && String(qc[0]?.quick_check || "").toLowerCase() === "ok";
  } catch {
    return false;
  } finally {
    if (ro) { try { ro.close(); } catch { /* 关闭只读连接忽略 */ } }
  }
}

function inspectTargetSqliteDir(dir) {
  let ents;
  try {
    ents = fs.readdirSync(dir, { withFileTypes: true });
  } catch (err) {
    if (err?.code === "ENOENT") return { ok: true, hasMain: false, hasSidecar: false };
    return { ok: false, reason: "target_unreadable", error: err };
  }
  let hasMain = false;
  let hasSidecar = false;
  for (const ent of ents) {
    const isMainName = STATE_SQLITE_RE.test(ent.name);
    const isSidecarName = STATE_SIDECAR_RE.test(ent.name);
    if (!isMainName && !isSidecarName) continue;
    const fp = path.join(dir, ent.name);
    let lst;
    try { lst = fs.lstatSync(fp); }
    catch (err) {
      if (err?.code === "ENOENT") continue;
      return { ok: false, reason: "target_unreadable", error: err };
    }
    if (lst.isSymbolicLink()) return { ok: false, reason: "target_symlink_refused", path: fp };
    if (!lst.isFile()) return { ok: false, reason: "target_non_regular_file", path: fp };
    if (isSidecarName) hasSidecar = true;
    if (isMainName) {
      if (lst.size <= 0) return { ok: false, reason: "target_empty_sqlite", path: fp };
      if (!verifyTargetSqliteQuickCheck(fp)) return { ok: false, reason: "target_corrupt_sqlite", path: fp };
      hasMain = true;
    }
  }
  return { ok: true, hasMain, hasSidecar };
}

function inspectSourceSidecars(fp) {
  let hasWal = false;
  let hasJournal = false;
  for (const suffix of ALL_SIDECAR_SUFFIXES) {
    const sp = `${fp}${suffix}`;
    const sst = lstatOrNull(sp);
    if (!sst) continue;
    if (suffix === "-journal") hasJournal = true;
    else hasWal = true;
  }
  return { hasWal, hasJournal, hasAny: hasWal || hasJournal };
}

function fsyncPathBestEffort(targetPath, isDir = false) {
  let fd = -1;
  try {
    fd = fs.openSync(targetPath, isDir ? fs.constants.O_RDONLY : fs.constants.O_RDWR);
    fs.fsyncSync(fd);
  } catch (err) {
    if (!IGNORABLE_FSYNC_CODES.has(err?.code)) throw err;
  } finally {
    if (fd >= 0) { try { fs.closeSync(fd); } catch { /* 关闭同步句柄忽略 */ } }
  }
}

function snapshotSqliteConsistent(srcPath, tmpDstPath) {
  const escapedDst = tmpDstPath.replace(/'/g, "''");
  const ro = new DatabaseSync(srcPath, { readOnly: true });
  try {
    ro.exec("PRAGMA busy_timeout = 0;");
    const qc = ro.prepare("PRAGMA quick_check(1)").all();
    const ok = qc.length > 0 && String(qc[0]?.quick_check || "").toLowerCase() === "ok";
    if (!ok) throw Object.assign(new Error("source sqlite quick_check failed"), { code: "SQLITE_CORRUPT" });
    ro.exec(`VACUUM INTO '${escapedDst}'`);
  } finally {
    try { ro.close(); } catch { /* 关闭只读连接忽略 */ }
  }
  fs.chmodSync(tmpDstPath, 0o600);
  const verify = new DatabaseSync(tmpDstPath, { readOnly: true });
  try {
    const vqc = verify.prepare("PRAGMA quick_check(1)").all();
    const vok = vqc.length > 0 && String(vqc[0]?.quick_check || "").toLowerCase() === "ok";
    if (!vok) throw Object.assign(new Error("migrated sqlite quick_check failed"), { code: "SQLITE_CORRUPT" });
  } finally {
    try { verify.close(); } catch { /* 关闭校验连接忽略 */ }
  }
  fsyncPathBestEffort(tmpDstPath, false);
}

/**
 * 一次性一致快照迁移：
 * 仅当目标目录干净、无任何源/目标伴随日志（-wal/-shm/-journal/-wal2）、
 * 仅存在单一内容源且 SQLite 只读事务快照（VACUUM INTO + quick_check + fsync）通过时原子替换；
 * 任何不可读、坏锁、伴随日志、活跃写事务、多旧库冲突均 fail-closed 保留原件并阻断启动。
 */
export function migrateLegacySqliteIfNeeded(baseDir, stableSqliteDir) {
  const resolvedBase = path.resolve(baseDir);
  const targetDir = path.resolve(stableSqliteDir);
  try { fs.mkdirSync(targetDir, { recursive: true, mode: 0o700 }); }
  catch (err) {
    return { migrated: false, blocked: true, source: targetDir, reason: "target_dir_error", message: err?.message || String(err) };
  }

  const preTarget = inspectTargetSqliteDir(targetDir);
  if (!preTarget.ok) return { migrated: false, blocked: true, source: preTarget.path || targetDir, reason: preTarget.reason, message: preTarget.error?.message || "" };
  if (preTarget.hasMain) return { migrated: false, source: null, reason: "already_migrated" };
  if (preTarget.hasSidecar) {
    log(`[codex-pool] 目标 SQLite 目录残留孤立伴随日志，已暂停旧库迁移以防提交丢失: ${targetDir}`);
    return { migrated: false, blocked: true, source: targetDir, reason: "target_sidecar_present" };
  }

  let dirs = [];
  try { dirs = fs.readdirSync(resolvedBase, { withFileTypes: true }); }
  catch (err) {
    if (err?.code === "ENOENT") return { migrated: false, source: null, reason: "no_legacy_source" };
    return { migrated: false, blocked: true, source: resolvedBase, reason: "base_unreadable", message: err?.message || String(err) };
  }

  const candidates = [];
  for (const ent of dirs) {
    if (ent.name === "_sqlite") continue;
    if (ent.isSymbolicLink() || !ent.isDirectory()) continue;
    const legacySqliteDir = path.join(resolvedBase, ent.name, "sqlite");
    let dirSt;
    try { dirSt = fs.lstatSync(legacySqliteDir); }
    catch (err) {
      if (err?.code === "ENOENT" || err?.code === "ENOTDIR") continue;
      return { migrated: false, blocked: true, source: legacySqliteDir, reason: "source_unreadable", message: err?.message || String(err) };
    }
    if (dirSt.isSymbolicLink()) {
      return { migrated: false, blocked: true, source: legacySqliteDir, reason: "source_symlink_refused" };
    }
    if (!dirSt.isDirectory()) continue;

    let files = [];
    try { files = fs.readdirSync(legacySqliteDir, { withFileTypes: true }); }
    catch (err) {
      if (err?.code === "ENOENT") continue;
      return { migrated: false, blocked: true, source: legacySqliteDir, reason: "source_unreadable", message: err?.message || String(err) };
    }

    const seenMain = new Set();
    for (const f of files) {
      if (STATE_SQLITE_RE.test(f.name)) {
        const fp = path.join(legacySqliteDir, f.name);
        let lst;
        try { lst = fs.lstatSync(fp); }
        catch (err) {
          if (err?.code === "ENOENT") continue;
          return { migrated: false, blocked: true, source: fp, reason: "source_unreadable", message: err?.message || String(err) };
        }
        if (lst.isSymbolicLink() || !lst.isFile()) {
          return { migrated: false, blocked: true, source: fp, reason: "source_symlink_refused" };
        }
        let sidecars;
        try { sidecars = inspectSourceSidecars(fp); }
        catch (err) {
          return { migrated: false, blocked: true, source: fp, reason: "source_unreadable", message: err?.message || String(err) };
        }
        if (lst.size <= 0) {
          if (sidecars.hasAny) {
            return {
              migrated: false,
              blocked: true,
              source: fp,
              reason: sidecars.hasWal ? "source_wal_present_paused" : "source_journal_present_paused",
            };
          }
          continue;
        }
        seenMain.add(f.name);
        candidates.push({ fp, name: f.name, size: lst.size, mtimeMs: lst.mtimeMs, sidecars });
      }
    }
    // 检出孤立伴随日志（无主库但存在 -wal/-shm/-journal/-wal2）
    for (const f of files) {
      if (!STATE_SIDECAR_RE.test(f.name)) continue;
      const baseName = f.name.replace(/-(?:wal|shm|journal|wal2)$/, "");
      if (seenMain.has(baseName)) continue;
      const sp = path.join(legacySqliteDir, f.name);
      return {
        migrated: false,
        blocked: true,
        source: sp,
        reason: f.name.endsWith("-journal") ? "source_journal_present_paused" : "source_wal_present_paused",
      };
    }
  }

  if (candidates.length === 0) return { migrated: false, source: null, reason: "no_legacy_source" };
  if (preTarget.hasSidecar) {
    log(`[codex-pool] 目标 SQLite 目录残留孤立伴随日志，已暂停旧库迁移以防提交丢失: ${targetDir}`);
    return { migrated: false, blocked: true, source: candidates[0].fp, reason: "target_sidecar_present" };
  }

  const withWal = candidates.find((c) => c.sidecars.hasWal);
  if (withWal) {
    log(`[codex-pool] 旧分片 SQLite 含伴随 WAL/SHM，已暂停迁移以防未 checkpoint 提交丢失: ${withWal.fp}`);
    return { migrated: false, blocked: true, source: withWal.fp, reason: "source_wal_present_paused" };
  }
  const withJournal = candidates.find((c) => c.sidecars.hasJournal);
  if (withJournal) {
    log(`[codex-pool] 旧分片 SQLite 含 rollback journal，可能存在未提交或待回滚事务，已暂停迁移: ${withJournal.fp}`);
    return { migrated: false, blocked: true, source: withJournal.fp, reason: "source_journal_present_paused" };
  }

  // 多旧库检查：除非内容 SHA-256 完全一致，否则拒绝擅自丢弃其他分片历史
  if (candidates.length > 1) {
    const hashes = new Set();
    for (const c of candidates) {
      try { hashes.add(sha256File(c.fp)); }
      catch (err) {
        return { migrated: false, blocked: true, source: c.fp, reason: "source_unreadable", message: err?.message || String(err) };
      }
    }
    if (hashes.size > 1) {
      log(`[codex-pool] 检测到 ${candidates.length} 个内容不同的旧分片 SQLite，已阻止单选覆盖以防历史丢失`);
      return {
        migrated: false,
        blocked: true,
        source: candidates[0].fp,
        sources: candidates.map((c) => c.fp),
        reason: "multiple_legacy_sqlite_sources",
      };
    }
  }

  const best = candidates[0];
  const lockFile = path.join(targetDir, ".mig.lock");
  let lockFd = -1;
  try {
    lockFd = fs.openSync(lockFile, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL, 0o600);
  } catch (err) {
    if (err?.code === "EEXIST") return { migrated: false, blocked: true, source: best.fp, reason: "migration_in_progress" };
    return { migrated: false, blocked: true, source: lockFile, reason: "lock_failed", message: err?.message || String(err) };
  }

  const dst = path.join(targetDir, best.name);
  const nonce = crypto.randomBytes(6).toString("hex");
  const tmp = `${dst}.mig-${nonce}`;
  try {
    // 清理上次掉电残留的未提交临时文件（仅在独占锁内操作）
    try {
      for (const ent of fs.readdirSync(targetDir, { withFileTypes: true })) {
        if (ent.isFile() && /^state_\d+\.sqlite\.mig-[0-9a-f]+$/.test(ent.name)) {
          try { fs.rmSync(path.join(targetDir, ent.name), { force: true }); } catch { /* 清理残留临时文件忽略 */ }
        }
      }
    } catch { /* 列举残留临时文件失败交由后续检查兜底 */ }

    const inLockTarget = inspectTargetSqliteDir(targetDir);
    if (!inLockTarget.ok) return { migrated: false, blocked: true, source: inLockTarget.path || targetDir, reason: inLockTarget.reason, message: inLockTarget.error?.message || "" };
    if (inLockTarget.hasMain) {
      return { migrated: false, source: null, reason: "already_migrated" };
    }
    if (inLockTarget.hasSidecar) {
      return { migrated: false, blocked: true, source: best.fp, reason: "target_sidecar_present" };
    }

    const preSidecars = inspectSourceSidecars(best.fp);
    if (preSidecars.hasWal) return { migrated: false, blocked: true, source: best.fp, reason: "source_wal_present_paused" };
    if (preSidecars.hasJournal) return { migrated: false, blocked: true, source: best.fp, reason: "source_journal_present_paused" };

    const beforeSt = fs.statSync(best.fp);
    snapshotSqliteConsistent(best.fp, tmp);
    const afterSt = fs.statSync(best.fp);
    const postSidecars = inspectSourceSidecars(best.fp);
    if (postSidecars.hasAny
      || afterSt.size !== beforeSt.size || afterSt.mtimeMs !== beforeSt.mtimeMs || afterSt.ino !== beforeSt.ino) {
      fs.rmSync(tmp, { force: true });
      log(`[codex-pool] 迁移快照期间源 SQLite 发生变化或产生日志，已中止并保留原库: ${best.fp}`);
      return { migrated: false, blocked: true, source: best.fp, reason: "source_mutated_during_copy" };
    }

    const finalTarget = inspectTargetSqliteDir(targetDir);
    if (!finalTarget.ok) {
      fs.rmSync(tmp, { force: true });
      return { migrated: false, blocked: true, source: finalTarget.path || targetDir, reason: finalTarget.reason, message: finalTarget.error?.message || "" };
    }
    if (finalTarget.hasMain) {
      fs.rmSync(tmp, { force: true });
      return { migrated: false, source: null, reason: "already_migrated" };
    }
    if (finalTarget.hasSidecar) {
      fs.rmSync(tmp, { force: true });
      return { migrated: false, blocked: true, source: best.fp, reason: "target_sidecar_present" };
    }

    fs.renameSync(tmp, dst);
    fsyncPathBestEffort(targetDir, true);
    log(`[codex-pool] 已通过只读事务快照无损迁移旧分片 SQLite 状态库至稳定目录: ${best.name}`);
    return { migrated: true, source: best.fp, target: dst };
  } catch (err) {
    try { fs.rmSync(tmp, { force: true }); } catch { /* 清理失败临时主库忽略 */ }
    const busy = err?.errcode === 5 || err?.errcode === 6 || /locked|busy/i.test(String(err?.message || ""));
    return {
      migrated: false,
      blocked: true,
      source: best.fp,
      reason: busy ? "source_locked_busy" : "sqlite_snapshot_failed",
      message: err?.message || String(err),
    };
  } finally {
    if (lockFd >= 0) { try { fs.closeSync(lockFd); } catch { /* 关闭迁移锁句柄忽略 */ } }
    try { fs.rmSync(lockFile, { force: true }); } catch { /* 清理迁移锁文件忽略 */ }
  }
}

export function decodeJwtPayload(jwt) {
  if (typeof jwt !== "string") return null;
  const parts = jwt.split(".");
  if (parts.length < 2) return null;
  try {
    const b64 = parts[1].replace(/-/g, "+").replace(/_/g, "/");
    const pad = b64.length % 4 ? "=".repeat(4 - (b64.length % 4)) : "";
    const obj = JSON.parse(Buffer.from(b64 + pad, "base64").toString("utf8"));
    return obj && typeof obj === "object" ? obj : null;
  } catch { /* 非标准 JWT 负载按空处理 */ return null; }
}

export function extractAuthIdentity(parsed) {
  if (!parsed || typeof parsed !== "object") return { accountId: "", sub: "", email: "" };
  const tok = parsed.tokens && typeof parsed.tokens === "object" ? parsed.tokens : {};
  const idClaims = decodeJwtPayload(tok.id_token);
  const accClaims = decodeJwtPayload(tok.access_token);
  const authNsId = idClaims?.["https://api.openai.com/auth"]?.chatgpt_account_id
    || accClaims?.["https://api.openai.com/auth"]?.chatgpt_account_id
    || "";
  const accountId = String(parsed.account_id || tok.account_id || authNsId || "").trim();
  const sub = String(parsed.sub || tok.sub || idClaims?.sub || accClaims?.sub || "").trim();
  const email = String(parsed.email || idClaims?.email || accClaims?.email || "").trim().toLowerCase();
  return { accountId, sub, email };
}

function parseTimestampMs(raw) {
  if (typeof raw === "number" && Number.isFinite(raw) && raw > 0) return raw < 1e12 ? raw * 1000 : raw;
  if (typeof raw === "string" && raw.trim()) {
    const t = Date.parse(raw);
    if (Number.isFinite(t) && t > 0) return t;
  }
  return 0;
}

function extractAuthFreshness(parsed) {
  const tok = parsed?.tokens && typeof parsed.tokens === "object" ? parsed.tokens : {};
  const acc = decodeJwtPayload(tok.access_token);
  const id = decodeJwtPayload(tok.id_token);
  const numSec = (v) => (typeof v === "number" && Number.isFinite(v) && v > 0 ? v * 1000 : 0);
  return {
    lastRefreshMs: parseTimestampMs(parsed?.last_refresh),
    jwtIatMs: Math.max(numSec(acc?.iat), numSec(id?.iat)),
    jwtExpMs: Math.max(numSec(acc?.exp), numSec(id?.exp)),
  };
}

/** 仅当双方均具备可比时间戳且分片严格更新于全局凭据时返回 true（任一方缺时间戳/同时间/更旧一律 fail-closed） */
export function isShardAuthStrictlyNewer(shardParsed, globalParsed) {
  const s = extractAuthFreshness(shardParsed);
  const g = extractAuthFreshness(globalParsed);
  if (s.lastRefreshMs > 0 && g.lastRefreshMs > 0) return s.lastRefreshMs > g.lastRefreshMs;
  if (s.lastRefreshMs > 0 || g.lastRefreshMs > 0) return false;
  if (s.jwtIatMs > 0 && g.jwtIatMs > 0 && s.jwtIatMs !== g.jwtIatMs) return s.jwtIatMs > g.jwtIatMs;
  if (s.jwtExpMs > 0 && g.jwtExpMs > 0 && s.jwtExpMs !== g.jwtExpMs) return s.jwtExpMs > g.jwtExpMs;
  return false;
}
