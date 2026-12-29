// ─────────────────────────────────────────────────────────────────────
//  install-codex-gen.mjs —— Codex 分代目录路径、唯一提交点 current.path、
//  单写协调锁、存活代租约与旧布局只读盘点（L1 非引擎模块）
//
//  规则 #5 隔离墙：非引擎模块，仅依赖 node:*、./config.mjs、./statefile.mjs。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import { asObj, loadState } from "./statefile.mjs";

export const SHA256_HEX_RE = /^[0-9a-f]{64}$/i;
export const GEN_ID_RE = /^[0-9a-f]{64}$/;
export const VERIFIER_REV = "s2.1-v1";

export const codexInstallDir = (opts = {}) => (opts.installDir ? path.resolve(opts.installDir) : path.join(opts.home || CFG.home, ".codnexture"));
export const codexStatePath = (opts = {}) => path.join(codexInstallDir(opts), "codex-install.json");
export const codexCurrentPathFile = (opts = {}) => path.join(codexInstallDir(opts), "current.path");
export const codexVersionsDir = (opts = {}) => path.join(codexInstallDir(opts), "versions");
export const codexVersionDir = (opts = {}, genId = "") => path.join(codexVersionsDir(opts), genId);
export const codexVersionBinaryPath = (opts = {}, genId = "") => path.join(codexVersionDir(opts, genId), "bin", "codex");
export const codexVersionManifestPath = (opts = {}, genId = "") => path.join(codexVersionDir(opts, genId), "manifest.json");
export const codexVersionReceiptPath = (opts = {}, genId = "") => path.join(codexVersionDir(opts, genId), "receipt.json");
export const codexVersionNoticesDir = (opts = {}, genId = "") => path.join(codexVersionDir(opts, genId), "notices");
export const codexStagingDir = (opts = {}) => path.join(codexInstallDir(opts), "staging");
export const codexDlCacheDir = (opts = {}) => path.join(codexInstallDir(opts), "dl-cache");
export const codexStateDir = (opts = {}) => path.join(codexInstallDir(opts), "state");
export const codexLockFile = (opts = {}) => path.join(codexStateDir(opts), "install.lock");
export const codexTxPath = (opts = {}) => path.join(codexStateDir(opts), "install-tx.json");
export const codexLastHealthyPath = (opts = {}) => path.join(codexStateDir(opts), "last-healthy.json");
export const codexVerifyEvidencePath = (opts = {}) => path.join(codexStateDir(opts), "verify-evidence.json");
export const codexLeasesDir = (opts = {}) => path.join(codexStateDir(opts), "leases");
export const codexUninstallIntentPath = (opts = {}) => path.join(codexStateDir(opts), "uninstall-intent.json");

export const statSig = (st) => ({ dev: st.dev, ino: st.ino, size: st.size, mtimeNs: st.mtimeNs, ctimeNs: st.ctimeNs });
export const sameStat = (a, b) => !!(a && b && a.dev === b.dev && a.ino === b.ino && a.size === b.size && a.mtimeNs === b.mtimeNs && a.ctimeNs === b.ctimeNs);

export function statRegularBigInt(filePath) {
  if (!filePath) return null;
  try {
    const st = fs.lstatSync(filePath, { bigint: true });
    return (!st.isSymbolicLink() && st.isFile()) ? statSig(st) : null;
  } catch { /* 文件缺失或不可访问 */ return null; }
}

export function isValidGenerationId(id) {
  return typeof id === "string" && GEN_ID_RE.test(id);
}

function firstPosInt(defVal, ...vals) {
  for (const v of vals) {
    if (v === null || v === undefined || typeof v === "boolean" || (typeof v === "string" && v.trim() === "")) continue;
    const n = Number(v);
    if (Number.isFinite(n) && Math.trunc(n) > 0) return Math.trunc(n);
  }
  return defVal;
}

function numIntOrDefault(defVal, ...vals) {
  for (const v of vals) {
    if (v === null || v === undefined || typeof v === "boolean" || (typeof v === "string" && v.trim() === "")) continue;
    const n = Number(v);
    if (Number.isFinite(n)) return Math.trunc(n);
  }
  return defVal;
}

/** 根据完整清单与双摘要推导不可变代 ID（与 Java CodexGenerationStore.computeGenerationId 逐字节一致） */
export function computeGenerationId(manifest = {}) {
  const raw = manifest.raw && typeof manifest.raw === "object" ? manifest.raw : manifest;
  const codexVersion = String(manifest.codexVersion || raw.codex_version || raw.codexVersion || "").trim();
  const version = String(manifest.version || raw.version || "").trim() || (codexVersion ? codexVersion.split(/\s+/).pop() || "" : "");
  const tag = String(manifest.tag || raw.tag || version || "").trim();
  const asset = String(manifest.asset || raw.asset || raw.assetName || raw.file || raw.zst_filename || "").trim();
  const builtAt = String(manifest.builtAt || raw.built_at || raw.builtAt || "").trim();
  const rawFilename = String(manifest.rawFilename || raw.raw_filename || raw.rawFilename || "").trim();
  const sha256Bin = String(manifest.sha256Bin || raw.sha256Bin || raw.sha256_bin || raw.binSha256 || raw.raw_sha256 || "").trim().toLowerCase();
  const sha256Zst = String(manifest.sha256Zst || raw.sha256Zst || raw.sha256_zst || raw.zstSha256 || raw.zst_sha256 || "").trim().toLowerCase();
  const sizeBin = firstPosInt(0, manifest.sizeBin, raw.sizeBin, raw.raw_size);
  const sizeZst = firstPosInt(0, manifest.sizeZst, raw.sizeZst, raw.zst_size, raw.size);
  const pageSize = firstPosInt(16384, raw.page_size_align, raw.pageSize, manifest.page_size_align, manifest.pageSize);
  const abi = String(manifest.abi || raw.abi || "arm64-v8a").trim() || "arm64-v8a";
  const compat = numIntOrDefault(1, manifest.compat, raw.compat);
  const payload = {
    abi,
    asset,
    builtAt,
    codexVersion,
    compat,
    pageSize,
    rawFilename,
    sha256Bin,
    sha256Zst,
    sizeBin,
    sizeZst,
    tag,
  };
  return crypto.createHash("sha256").update(JSON.stringify(payload), "utf8").digest("hex");
}

export function fsyncDirSafe(dirPath) {
  let fd = null;
  try {
    fd = fs.openSync(dirPath, "r");
    fs.fsyncSync(fd);
    return true;
  } catch { /* Android/部分文件系统目录 fsync 返回 EINVAL 时降级记录并返回 false */ return false; } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch { /* 关闭目录句柄忽略 */ } }
  }
}

export function writeFileFsyncAtomic(dstPath, content, { mode = 0o600, injectFail = "" } = {}) {
  const dir = path.dirname(dstPath);
  fs.mkdirSync(dir, { recursive: true });
  const tmp = path.join(dir, `.${path.basename(dstPath)}.tmp-${process.pid}-${crypto.randomBytes(6).toString("hex")}`);
  let fd = null;
  try {
    fd = fs.openSync(tmp, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL, mode);
    const buf = Buffer.isBuffer(content) ? content : Buffer.from(String(content), "utf8");
    let off = 0;
    while (off < buf.length) {
      const n = fs.writeSync(fd, buf, off, buf.length - off);
      if (n <= 0) throw new Error("short write");
      off += n;
    }
    fs.fsyncSync(fd);
    fs.closeSync(fd);
    fd = null;
    if (injectFail === "pointer_rename_fail") throw Object.assign(new Error("Injected pointer_rename_fail"), { code: "ERR_POINTER_RENAME_FAIL" });
    fs.renameSync(tmp, dstPath);
    fsyncDirSafe(dir);
  } catch (err) {
    if (fd !== null) { try { fs.closeSync(fd); } catch { /* 清理失败句柄忽略 */ } }
    try { fs.rmSync(tmp, { force: true }); } catch { /* 清理临时文件忽略 */ }
    throw err;
  }
}

/** 严格读取唯一提交点 current.path：仅接受普通文件、单行 64-hex 小写代 ID，拒绝软链/多行/斜杠/越界 */
export function readCurrentGenerationPointer(opts = {}) {
  const ptrPath = codexCurrentPathFile(opts);
  let lst;
  try { lst = fs.lstatSync(ptrPath, { bigint: true }); } catch (e) {
    if (e?.code === "ENOENT") return { ok: false, exists: false, generationId: "", reason: "", ptrPath, stat: null };
    return { ok: false, exists: true, generationId: "", reason: "corrupt_current_pointer", ptrPath, stat: null };
  }
  if (lst.isSymbolicLink() || !lst.isFile() || lst.size === 0n || lst.size > 128n) {
    return { ok: false, exists: true, generationId: "", reason: "corrupt_current_pointer", ptrPath, stat: null };
  }
  let fd = null;
  try {
    fd = fs.openSync(ptrPath, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0));
    const fst = fs.fstatSync(fd, { bigint: true });
    if (!fst.isFile() || fst.dev !== lst.dev || fst.ino !== lst.ino || fst.size > 128n) {
      return { ok: false, exists: true, generationId: "", reason: "corrupt_current_pointer", ptrPath, stat: null };
    }
    const buf = Buffer.alloc(Number(fst.size));
    const n = fs.readSync(fd, buf, 0, buf.length, 0);
    const raw = buf.subarray(0, n).toString("utf8");
    const lines = raw.replace(/\r?\n$/, "").split(/\r?\n/);
    if (lines.length !== 1 || !isValidGenerationId(lines[0])) {
      return { ok: false, exists: true, generationId: "", reason: "corrupt_current_pointer", ptrPath, stat: null };
    }
    return { ok: true, exists: true, generationId: lines[0], reason: "", ptrPath, stat: statSig(fst) };
  } catch { /* 读取指针异常按损坏处理 */
    return { ok: false, exists: true, generationId: "", reason: "corrupt_current_pointer", ptrPath, stat: null };
  } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch { /* 关闭指针句柄忽略 */ } }
  }
}

export function writeCurrentPointerAtomic(opts = {}, generationId, { injectFail = "" } = {}) {
  if (!isValidGenerationId(generationId)) throw Object.assign(new Error("Invalid generationId"), { code: "ERR_INVALID_GENERATION_ID" });
  const ptrPath = codexCurrentPathFile(opts);
  writeFileFsyncAtomic(ptrPath, `${generationId}\n`, { mode: 0o600, injectFail });
  const back = readCurrentGenerationPointer(opts);
  if (!back.ok || back.generationId !== generationId) {
    throw Object.assign(new Error("Pointer read-back mismatch"), { code: "ERR_POINTER_READBACK" });
  }
  return back;
}

/** 读取进程启动时间（/proc/<pid>/stat 第 22 字段），防止 PID 复用误判存活 */
export function readProcStartTime(pid) {
  const n = Number(pid);
  if (!Number.isInteger(n) || n <= 0) return "";
  try {
    const raw = fs.readFileSync(`/proc/${n}/stat`, "utf8");
    const rp = raw.lastIndexOf(")");
    if (rp < 0) return "";
    const fields = raw.slice(rp + 2).trim().split(/\s+/);
    return fields[19] || "";
  } catch { /* 非 Linux 或进程已退出 */ return ""; }
}

export function isPidAlive(pid, expectedStartTime = "") {
  const n = Number(pid);
  if (!Number.isInteger(n) || n <= 0) return false;
  try { process.kill(n, 0); } catch (e) { if (e?.code !== "EPERM") return false; }
  if (expectedStartTime) {
    const curStart = readProcStartTime(n);
    if (curStart && curStart !== expectedStartTime) return false;
  }
  return true;
}

export function verifyCoordinatorFence(opts = {}) {
  if (opts.coordinatorPid !== undefined && opts.coordinatorPid !== null && !isPidAlive(opts.coordinatorPid)) {
    return false;
  }
  if (opts.coordinatorToken) {
    try {
      const rec = JSON.parse(fs.readFileSync(codexLockFile(opts), "utf8"));
      if (!rec || rec.active !== true || rec.token !== opts.coordinatorToken) return false;
      const start = rec.ownerStartTime || rec.holderStartTime || rec.procStartTime || "";
      if (rec.holderPid && !isPidAlive(rec.holderPid, start)) return false;
    } catch { /* 读取协调器锁异常按失活处理 */ return false; }
  }
  return true;
}

function acquireGateDir(gateDir) {
  for (let i = 0; i < 40; i++) {
    try { fs.mkdirSync(gateDir, { mode: 0o700 }); return true; } catch (e) {
      if (e?.code !== "EEXIST") throw e;
      try {
        const st = fs.statSync(gateDir);
        if (Date.now() - st.mtimeMs > 10_000) fs.rmdirSync(gateDir);
      } catch { /* 短临界区门锁清理竞争忽略 */ }
    }
  }
  return false;
}

/** 稳定 inode 锁 state/install.lock：仅按进程存活判断，绝不按 120s 年龄抢锁，释放时校验 token 不删锁文件 */
export function acquireCodexInstallLock(opts = {}) {
  const stateDir = codexStateDir(opts);
  const lockPath = codexLockFile(opts);
  const gateDir = `${lockPath}.gate`;
  fs.mkdirSync(stateDir, { recursive: true });

  // 协调器透传 token 模式：不抢第二把锁，仅校验协调器活着且锁归属未漂移
  if (opts.coordinatorToken) {
    if (!verifyCoordinatorFence(opts)) throw Object.assign(new Error("Install coordinator lost or lock token changed"), { code: "ERR_COORDINATOR_LOST" });
    return { lockPath, token: opts.coordinatorToken, delegated: true, release: () => {} };
  }

  if (!acquireGateDir(gateDir)) throw Object.assign(new Error("Install lock gate busy"), { code: "ERR_INSTALL_LOCK_BUSY" });

  try {
    const fd = fs.openSync(lockPath, fs.constants.O_RDWR | fs.constants.O_CREAT, 0o600);
    try {
      const existingRaw = fs.readFileSync(fd, "utf8").trim();
      if (existingRaw) {
        let rec = null;
        try { rec = JSON.parse(existingRaw); } catch { /* 损坏锁记录可覆盖 */ }
        const existingStart = rec ? (rec.ownerStartTime || rec.holderStartTime || rec.procStartTime || "") : "";
        if (rec && rec.active === true && isPidAlive(rec.holderPid, existingStart)) {
          throw Object.assign(
            new Error(`Install lock busy (holder pid=${rec.holderPid}, op=${rec.operationId || ""})`),
            { code: "ERR_INSTALL_LOCK_BUSY", holder: rec },
          );
        }
      }
      const token = crypto.randomBytes(12).toString("hex");
      const holderPid = opts.holderPid ?? process.pid;
      const ownerStartTime = opts.ownerStartTime ?? opts.holderStartTime ?? readProcStartTime(holderPid);
      const record = {
        active: true,
        holderPid,
        ownerStartTime,
        operationId: String(opts.operationId || `op-${Date.now()}-${token.slice(0, 6)}`),
        targetKey: String(opts.targetKey || ""),
        token,
        acquiredAt: Number.isFinite(opts.acquiredAt) ? opts.acquiredAt : Date.now(),
        coordinator: "node",
      };
      const payload = Buffer.from(JSON.stringify(record) + "\n", "utf8");
      fs.ftruncateSync(fd, 0);
      fs.writeSync(fd, payload, 0, payload.length, 0);
      fs.fsyncSync(fd);
      let released = false;
      return {
        lockPath,
        token,
        operationId: record.operationId,
        delegated: false,
        verifyOwnership() {
          try {
            const cur = JSON.parse(fs.readFileSync(lockPath, "utf8"));
            return Boolean(cur && cur.active === true && cur.token === token);
          } catch { /* 锁校验读取失败按失去所有权处理 */ return false; }
        },
        release() {
          if (released) return;
          released = true;
          let relGate = false;
          try { relGate = acquireGateDir(gateDir); } catch { /* 释放阶段门锁异常不阻塞检查 token */ }
          let rfd = null;
          try {
            rfd = fs.openSync(lockPath, fs.constants.O_RDWR, 0o600);
            const curRaw = fs.readFileSync(rfd, "utf8").trim();
            const cur = curRaw ? JSON.parse(curRaw) : null;
            if (!cur || cur.token !== token) return; // 迟到回调绝不可清除新持有者的锁
            const closed = Buffer.from(JSON.stringify({ ...cur, active: false, releasedAt: Date.now() }) + "\n", "utf8");
            fs.ftruncateSync(rfd, 0);
            fs.writeSync(rfd, closed, 0, closed.length, 0);
            fs.fsyncSync(rfd);
          } catch { /* 锁释放 I/O 异常不抛出覆盖主错 */ } finally {
            if (rfd !== null) { try { fs.closeSync(rfd); } catch { /* 关闭释放句柄忽略 */ } }
            if (relGate) { try { fs.rmdirSync(gateDir); } catch { /* 释放门锁目录忽略 */ } }
          }
        },
      };
    } finally {
      try { fs.closeSync(fd); } catch { /* 关闭锁文件句柄忽略 */ }
    }
  } finally {
    try { fs.rmdirSync(gateDir); } catch { /* 释放门锁目录忽略 */ }
  }
}

/** 存活代租约：运行期持有活跃租约时，GC 绝不删除该代目录 */
export function acquireGenerationLease({ home, installDir, generationId, ownerPid = process.pid, token = "", owner = "node" } = {}) {
  if (!isValidGenerationId(generationId)) throw new Error("Invalid generationId for lease");
  const dir = codexLeasesDir({ home, installDir });
  fs.mkdirSync(dir, { recursive: true });
  const id = token || `${ownerPid}-${crypto.randomBytes(6).toString("hex")}`;
  const leasePath = path.join(dir, `${id}.lease.json`);
  const ownerStartTime = readProcStartTime(ownerPid);
  const now = Date.now();
  const rec = { leaseId: id, token: id, generationId, pid: ownerPid, ownerPid, ownerStartTime, owner, acquiredAt: now, createdAt: now };
  writeFileFsyncAtomic(leasePath, JSON.stringify(rec) + "\n", { mode: 0o600 });
  return { leasePath, ...rec };
}

export function attachShardGenerationLease({ home = CFG.home, installDir = "", generationId = "", pid = 0, client = null } = {}) {
  if (!isValidGenerationId(generationId)) return null;
  const ownerPid = Number(pid || client?.pid || 0);
  if (!Number.isInteger(ownerPid) || ownerPid <= 1) return null;
  try {
    return acquireGenerationLease({ home, installDir, generationId, ownerPid, owner: "codex-pool" });
  } catch { /* 写租约失败不阻断已启动进程 */ return null; }
}

export function releaseGenerationLease(lease) {
  if (!lease?.leasePath) return;
  try { fs.rmSync(lease.leasePath, { force: true }); } catch { /* 清理租约忽略 */ }
}

export function listActiveLeases(opts = {}) {
  const dir = codexLeasesDir(opts);
  const active = [];
  let entries = [];
  try { entries = fs.readdirSync(dir); } catch { /* 租约目录不存在返回空列表 */ return active; }
  for (const name of entries) {
    if (!name.endsWith(".lease.json") && !name.endsWith(".json")) continue;
    const fp = path.join(dir, name);
    try {
      const rec = JSON.parse(fs.readFileSync(fp, "utf8"));
      const ownerPid = rec?.ownerPid ?? rec?.pid;
      const ownerStartTime = rec?.ownerStartTime || rec?.procStartTime || "";
      if (rec && isValidGenerationId(rec.generationId) && isPidAlive(ownerPid, ownerStartTime)) {
        active.push({ leasePath: fp, ...rec, ownerPid, ownerStartTime });
      } else {
        fs.rmSync(fp, { force: true });
      }
    } catch { /* 损坏租约文件清理 */ try { fs.rmSync(fp, { force: true }); } catch { /* 清理失败忽略 */ } }
  }
  return active;
}

/** 旧扁平布局只读盘点（绝不修改原文件，也不伪造收据） */
export function inspectLegacyCodexLayout(opts = {}) {
  const installDir = codexInstallDir(opts);
  const legacyBinPath = path.join(installDir, "bin", "codex");
  const legacyStatePath = codexStatePath(opts);
  const ptr = readCurrentGenerationPointer(opts);
  let hasLegacyBinary = false, actualSha256 = "";
  try {
    const st = fs.lstatSync(legacyBinPath);
    if (!st.isSymbolicLink() && st.isFile() && st.size >= 64) {
      hasLegacyBinary = true;
      actualSha256 = crypto.createHash("sha256").update(fs.readFileSync(legacyBinPath)).digest("hex");
    }
  } catch { /* 旧二进制不存在 */ }
  const { data, missing, bad } = loadState(legacyStatePath, { shape: asObj, fallback: () => null });
  const legacyState = missing || bad || !data ? null : data;
  return {
    hasLegacyBinary,
    hasLegacyState: Boolean(legacyState),
    hasCurrentPointer: ptr.exists,
    currentPointerValid: ptr.ok,
    legacyBinPath,
    legacyStatePath,
    legacyState,
    actualSha256,
  };
}
