// ─────────────────────────────────────────────────────────────────────
//  install-codex-seal.mjs —— Codex ELF64 16KB 校验、同代解析与统一完整性校验合同（L1 非引擎模块）
//
//  规则 #5 隔离墙：非引擎模块，仅依赖 node:*、./statefile.mjs、./provider-util.mjs、./install-codex-gen.mjs。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { asObj, loadState } from "./statefile.mjs";
import { sha256TimingSafeEqual } from "./provider-util.mjs";
import {
  GEN_ID_RE,
  SHA256_HEX_RE,
  VERIFIER_REV,
  acquireCodexInstallLock,
  acquireGenerationLease,
  attachShardGenerationLease,
  codexCurrentPathFile,
  codexInstallDir,
  codexLastHealthyPath,
  codexLeasesDir,
  codexLockFile,
  codexStagingDir,
  codexStateDir,
  codexStatePath,
  codexTxPath,
  codexUninstallIntentPath,
  codexVerifyEvidencePath,
  codexVersionBinaryPath,
  codexVersionDir,
  codexVersionManifestPath,
  codexVersionNoticesDir,
  codexVersionReceiptPath,
  codexVersionsDir,
  computeGenerationId,
  fsyncDirSafe,
  inspectLegacyCodexLayout,
  isPidAlive,
  isValidGenerationId,
  listActiveLeases,
  readCurrentGenerationPointer,
  readProcStartTime,
  releaseGenerationLease,
  sameStat,
  statRegularBigInt,
  statSig,
  verifyCoordinatorFence,
  writeCurrentPointerAtomic,
  writeFileFsyncAtomic,
} from "./install-codex-gen.mjs";

export {
  GEN_ID_RE,
  SHA256_HEX_RE,
  VERIFIER_REV,
  acquireCodexInstallLock,
  acquireGenerationLease,
  attachShardGenerationLease,
  codexCurrentPathFile,
  codexInstallDir,
  codexLastHealthyPath,
  codexLeasesDir,
  codexLockFile,
  codexStagingDir,
  codexStateDir,
  codexStatePath,
  codexTxPath,
  codexUninstallIntentPath,
  codexVerifyEvidencePath,
  codexVersionBinaryPath,
  codexVersionDir,
  codexVersionManifestPath,
  codexVersionNoticesDir,
  codexVersionReceiptPath,
  codexVersionsDir,
  computeGenerationId,
  fsyncDirSafe,
  inspectLegacyCodexLayout,
  isPidAlive,
  isValidGenerationId,
  listActiveLeases,
  readCurrentGenerationPointer,
  readProcStartTime,
  releaseGenerationLease,
  verifyCoordinatorFence,
  writeCurrentPointerAtomic,
  writeFileFsyncAtomic,
};

const CODEX_SEAL_CACHE = new Map();
const PAGE_16K = 16384n;
const GEN_TAG_RE = /^(?:codex-cli\s+|rust-v|v)/i;
const normTagVer = (v) => String(v || "").trim().replace(GEN_TAG_RE, "");

function inferGenerationFromBinPath(binPath) {
  if (!binPath) return null;
  const bp = path.resolve(binPath);
  if (path.basename(bp) !== "codex") return null;
  const binDir = path.dirname(bp);
  if (path.basename(binDir) !== "bin") return null;
  const genDir = path.dirname(binDir);
  const genId = path.basename(genDir);
  if (!isValidGenerationId(genId) || path.basename(path.dirname(genDir)) !== "versions") return null;
  return {
    generationId: genId,
    genDir,
    binaryPath: bp,
    manifestPath: path.join(genDir, "manifest.json"),
    receiptPath: path.join(genDir, "receipt.json"),
    noticesDir: path.join(genDir, "notices"),
  };
}

function readRegularJsonObj(filePath) {
  if (!filePath) return { ok: false, missing: true, data: null };
  try {
    const lst = fs.lstatSync(filePath);
    if (lst.isSymbolicLink() || !lst.isFile() || lst.size <= 0 || lst.size > 1048576) return { ok: false, missing: false, data: null };
    const { data, missing, bad } = loadState(filePath, { shape: asObj, fallback: () => null });
    return { ok: !missing && !bad && Boolean(data), missing: Boolean(missing), data: !missing && !bad ? data : null };
  } catch { return { ok: false, missing: true, data: null }; }
}

function buildGenerationMatch(gen, binaryPath = gen.binaryPath) {
  const rec = readRegularJsonObj(gen.receiptPath);
  return {
    found: fs.existsSync(binaryPath),
    generationId: gen.generationId,
    binaryPath,
    manifestPath: gen.manifestPath,
    receiptPath: gen.receiptPath,
    noticesDir: gen.noticesDir,
    receipt: rec.data ? { ...rec.data, generationId: gen.generationId } : null,
    source: "generation",
    legacy: false,
    corruptPointer: false,
  };
}

/** 校验 ELF64 Little-Endian AArch64 (EM_AARCH64 = 183) 头部魔数 */
export function verifyElf64Aarch64Header(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 20) return false;
  if (buf[0] !== 0x7f || buf[1] !== 0x45 || buf[2] !== 0x4c || buf[3] !== 0x46) return false;
  if (buf[4] !== 2 || buf[5] !== 1) return false;
  return buf.readUInt16LE(18) === 183;
}

/** 校验 ELF64 AArch64 头与 PT_LOAD 16KB 页对齐及同余（保留 CCAPP_TEST 旧桩头兼容，显式 require16k 或含完整程序头表时强制核验） */
export function inspectElf64Aarch64Fd(fd, fileSizeBig, { require16k = false } = {}) {
  if (fileSizeBig < 64n) return { ok: false, reason: "invalid_elf_header", page16kSafe: false };
  const hdr = Buffer.alloc(64);
  if (fs.readSync(fd, hdr, 0, 64, 0) < 64 || !verifyElf64Aarch64Header(hdr)) {
    return { ok: false, reason: "invalid_elf_header", page16kSafe: false };
  }
  const ePhoff = hdr.readBigUInt64LE(32);
  const ePhentsize = hdr.readUInt16LE(54);
  const ePhnum = hdr.readUInt16LE(56);
  const strict = require16k === true || process.env.CCAPP_TEST !== "1" || ePhentsize === 56;
  if (!strict) return { ok: true, reason: "", page16kSafe: true };
  if (ePhentsize < 56 || ePhnum <= 0 || ePhnum > 128 || ePhoff < 64n || ePhoff + BigInt(ePhnum) * BigInt(ePhentsize) > fileSizeBig) {
    return { ok: false, reason: "elf_not_16k_aligned", page16kSafe: false };
  }
  const phBuf = Buffer.alloc(ePhnum * ePhentsize);
  if (fs.readSync(fd, phBuf, 0, phBuf.length, Number(ePhoff)) < phBuf.length) {
    return { ok: false, reason: "elf_not_16k_aligned", page16kSafe: false };
  }
  let sawLoad = false;
  for (let i = 0; i < ePhnum; i++) {
    const off = i * ePhentsize;
    if (phBuf.readUInt32LE(off) !== 1) continue; // PT_LOAD
    sawLoad = true;
    const pOffset = phBuf.readBigUInt64LE(off + 8);
    const pVaddr = phBuf.readBigUInt64LE(off + 16);
    const pAlign = phBuf.readBigUInt64LE(off + 48);
    const pow2 = pAlign > 0n && (pAlign & (pAlign - 1n)) === 0n;
    if (!pow2 || pAlign < PAGE_16K || (pOffset % PAGE_16K) !== (pVaddr % PAGE_16K)) {
      return { ok: false, reason: "elf_not_16k_aligned", page16kSafe: false };
    }
  }
  return sawLoad ? { ok: true, reason: "", page16kSafe: true } : { ok: false, reason: "elf_not_16k_aligned", page16kSafe: false };
}

export function inspectElf64Aarch64File(filePath, opts = {}) {
  let fd = null;
  try {
    const lst = fs.lstatSync(filePath, { bigint: true });
    if (lst.isSymbolicLink() || !lst.isFile()) return { ok: false, reason: "missing_or_invalid_binary", page16kSafe: false };
    fd = fs.openSync(filePath, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0));
    const fst = fs.fstatSync(fd, { bigint: true });
    if (!fst.isFile() || fst.dev !== lst.dev || fst.ino !== lst.ino) return { ok: false, reason: "missing_or_invalid_binary", page16kSafe: false };
    return inspectElf64Aarch64Fd(fd, fst.size, opts);
  } catch { /* 读取 ELF 异常按缺失或损坏拒绝 */ return { ok: false, reason: "missing_or_invalid_binary", page16kSafe: false }; } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch { /* 关闭 ELF 句柄忽略 */ } }
  }
}

export function codexBinaryPath(opts = {}) {
  return resolveCodexGeneration(opts).binaryPath;
}

export function readCodexInstallState(opts = {}) {
  return resolveCodexGeneration(opts).receipt;
}

/** 单次同代解析：有受管 current.path 时即使 CCAPP_TEST=1 也以 current.path 为唯一权威，绝不跨代混读收据 */
export function resolveCodexGeneration(opts = {}) {
  const legacyBin = path.join(codexInstallDir(opts), "bin", "codex");
  const legacyStatePath = codexStatePath(opts);

  if (opts.binPath) {
    const bp = path.resolve(opts.binPath);
    const inferred = inferGenerationFromBinPath(bp);
    if (inferred) return buildGenerationMatch(inferred, bp);
    const ptr = readCurrentGenerationPointer(opts);
    if (!ptr.exists && bp === path.resolve(legacyBin)) {
      const rec = readRegularJsonObj(legacyStatePath);
      return {
        found: fs.existsSync(bp), generationId: "legacy", binaryPath: bp, manifestPath: "",
        receiptPath: legacyStatePath, noticesDir: "", receipt: rec.data, source: "legacy", legacy: true, corruptPointer: false,
      };
    }
    return {
      found: fs.existsSync(bp), generationId: "", binaryPath: bp, manifestPath: "",
      receiptPath: "", noticesDir: "", receipt: null, source: "override", legacy: false, corruptPointer: false,
    };
  }

  const ptr = readCurrentGenerationPointer(opts);
  if (ptr.ok) {
    const g = ptr.generationId;
    return buildGenerationMatch({
      generationId: g,
      binaryPath: codexVersionBinaryPath(opts, g),
      manifestPath: codexVersionManifestPath(opts, g),
      receiptPath: codexVersionReceiptPath(opts, g),
      noticesDir: codexVersionNoticesDir(opts, g),
    });
  }
  if (ptr.exists) {
    return {
      found: false, generationId: "", binaryPath: "", manifestPath: "", receiptPath: "", noticesDir: "",
      receipt: null, source: "none", legacy: false, corruptPointer: true,
    };
  }

  const envBin = !opts.home && !opts.installDir ? (process.env.CCAPP_CODEX_BIN || process.env.CCAPP_CODEX || "") : "";
  if (envBin) {
    const bp = path.resolve(envBin);
    const inferred = inferGenerationFromBinPath(bp);
    if (inferred) return buildGenerationMatch(inferred, bp);
    if (bp === path.resolve(legacyBin)) {
      const rec = readRegularJsonObj(legacyStatePath);
      return {
        found: fs.existsSync(bp), generationId: "legacy", binaryPath: bp, manifestPath: "",
        receiptPath: legacyStatePath, noticesDir: "", receipt: rec.data, source: "legacy", legacy: true, corruptPointer: false,
      };
    }
    return {
      found: fs.existsSync(bp), generationId: "", binaryPath: bp, manifestPath: "",
      receiptPath: "", noticesDir: "", receipt: null, source: "override", legacy: false, corruptPointer: false,
    };
  }

  const rec = readRegularJsonObj(legacyStatePath);
  const receipt = rec.data;
  const found = fs.existsSync(legacyBin);
  return {
    found, generationId: found || receipt ? "legacy" : "", binaryPath: legacyBin, manifestPath: "",
    receiptPath: legacyStatePath, noticesDir: "", receipt, source: found || receipt ? "legacy" : "none", legacy: true, corruptPointer: false,
  };
}

export function isCodexInstalled(opts = {}) {
  const bin = codexBinaryPath(opts);
  if (!bin) return false;
  let fd = null;
  try {
    const st = fs.lstatSync(bin);
    if (st.isSymbolicLink() || !st.isFile() || st.size < 64) return false;
    fd = fs.openSync(bin, "r");
    const head = Buffer.alloc(20);
    return fs.readSync(fd, head, 0, 20, 0) === 20 && verifyElf64Aarch64Header(head);
  } catch { /* 二进制未安装或不可读 */ return false; } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch { /* 关闭只读探测句柄忽略 */ } }
  }
}

function readVerifyEvidence(opts = {}) {
  const { data, missing, bad } = loadState(codexVerifyEvidencePath(opts), { shape: asObj, fallback: () => null });
  return missing || bad || !data ? null : data;
}

function writeVerifyEvidence(opts = {}, ev) {
  try { writeFileFsyncAtomic(codexVerifyEvidencePath(opts), JSON.stringify(ev) + "\n", { mode: 0o600 }); } catch { /* 写校验失败证据尽力而为 */ }
}

function clearVerifyEvidence(opts = {}) {
  try { fs.rmSync(codexVerifyEvidencePath(opts), { force: true }); } catch { /* 清除校验失败证据忽略 */ }
}

function stateFromReason(reason, hasPointerOrFile) {
  if (!reason) return "ok";
  if (["corrupt_current_pointer", "sha256_mismatch", "manifest_digest_mismatch", "manifest_signature_invalid", "missing_manifest", "missing_or_invalid_notices", "notices_digest_mismatch", "concurrent_modification"].includes(reason)) return "damaged";
  if (reason === "invalid_elf_header" || reason === "elf_not_16k_aligned" || reason === "version_too_old") return "incompatible";
  if (reason === "missing_install_seal" || reason === "invalid_seal") return "unverified";
  return hasPointerOrFile ? "damaged" : "missing";
}

function verifyGenerationMetadataSeal(resolved, expected, opts = {}) {
  const rec = resolved.receipt;
  if (!rec || typeof rec !== "object") return { ok: false, reason: "missing_install_seal" };
  const recTag = String(rec.tag || rec.version || "").trim();
  if (!recTag) return { ok: false, reason: "invalid_seal" };
  if (resolved.manifestPath) {
    const man = readRegularJsonObj(resolved.manifestPath);
    if (!man.ok || !man.data) return { ok: false, reason: "missing_manifest" };
    const mSha = String(man.data.sha256Bin ?? man.data.sha256_bin ?? man.data.binSha256 ?? man.data.raw_sha256 ?? "").trim().toLowerCase();
    const mTag = String(man.data.tag || man.data.version || man.data.codex_version || "").trim();
    if (!SHA256_HEX_RE.test(mSha) || mSha !== expected || !mTag || normTagVer(mTag) !== normTagVer(recTag)) {
      return { ok: false, reason: "manifest_digest_mismatch" };
    }
    const pubKey = opts.publicKeyPem || opts.publicKey || "";
    if (pubKey) {
      const sig = String(man.data.signature || man.data.sig || "").trim();
      if (!sig) return { ok: false, reason: "manifest_signature_invalid" };
      const keys = Object.keys(man.data).filter((k) => k !== "signature" && k !== "sig").sort();
      const ordered = {};
      for (const k of keys) ordered[k] = man.data[k];
      let sigOk = false;
      try { sigOk = crypto.verify(null, Buffer.from(JSON.stringify(ordered), "utf8"), pubKey, Buffer.from(sig, "base64")); }
      catch { sigOk = false; }
      if (!sigOk) return { ok: false, reason: "manifest_signature_invalid" };
    }
  }
  if (resolved.noticesDir) {
    let nst = null;
    try { nst = fs.lstatSync(resolved.noticesDir); } catch { nst = null; }
    if (!nst || nst.isSymbolicLink() || !nst.isDirectory()) return { ok: false, reason: "missing_or_invalid_notices" };
    const reqNotices = new Set(["LICENSE", "MODIFICATIONS.txt"]);
    const digests = rec.noticeDigests && typeof rec.noticeDigests === "object" && !Array.isArray(rec.noticeDigests) ? rec.noticeDigests : null;
    if (digests) for (const k of Object.keys(digests)) reqNotices.add(k);
    for (const name of reqNotices) {
      if (!name || name.includes("/") || name.includes("\\") || name.includes("..")) return { ok: false, reason: "missing_or_invalid_notices" };
      const nf = path.join(resolved.noticesDir, name);
      let fst = null;
      try { fst = fs.lstatSync(nf); } catch { fst = null; }
      if (!fst || fst.isSymbolicLink() || !fst.isFile() || fst.size <= 0) return { ok: false, reason: "missing_or_invalid_notices" };
      if (digests && typeof digests[name] === "string" && SHA256_HEX_RE.test(digests[name])) {
        const actual = crypto.createHash("sha256").update(fs.readFileSync(nf)).digest("hex");
        if (!sha256TimingSafeEqual(actual, digests[name].toLowerCase())) return { ok: false, reason: "notices_digest_mismatch" };
      }
    }
  }
  return { ok: true, reason: "" };
}

/** 统一校验合同：{ ok, generationId, expectedDigest, level, state, reason, checkedAt, verifierRev, ... } */
export function verifyCodexGeneration(opts = {}) {
  const level = opts.level === "quick" ? "quick" : "full";
  const verifierRev = String(opts.verifierRev || VERIFIER_REV);
  const checkedAt = Date.now();
  const require16k = opts.require16k === true;
  const resolved = resolveCodexGeneration(opts);
  const binPath = opts.binPath ? path.resolve(opts.binPath) : resolved.binaryPath;
  const statePath = resolved.receiptPath || codexStatePath(opts);
  const state = resolved.receipt;
  const version = String(state?.version || state?.tag || "").trim();
  const rawExp = String(state?.sha256Bin || "").trim().toLowerCase();
  const expected = SHA256_HEX_RE.test(rawExp) ? rawExp : "";
  const generationId = resolved.generationId || "";

  const prevEv = readVerifyEvidence(opts);
  const matchingPrevFail = Boolean(prevEv && !prevEv.ok
    && (!generationId || !prevEv.generationId || prevEv.generationId === generationId)
    && (!expected || !prevEv.expectedDigest || prevEv.expectedDigest === expected));

  const buildResult = (ok, reason, actual = "", mode = "sealed", hasFullFail = false, fullFailReason = "") => ({
    ok, generationId, expectedDigest: expected, actualDigest: actual, level,
    state: ok ? "ok" : stateFromReason(reason, resolved.corruptPointer || resolved.source === "generation" || fs.existsSync(binPath || "\0")),
    reason, checkedAt, verifierRev, expected, actual, version, binPath, source: resolved.source, mode,
    hasFullFailureEvidence: hasFullFail, fullFailureReason: hasFullFail ? fullFailReason : "",
  });

  if (resolved.corruptPointer) {
    CODEX_SEAL_CACHE.delete(binPath);
    const res = buildResult(false, "corrupt_current_pointer", "", "sealed", true, "corrupt_current_pointer");
    if (level === "full") writeVerifyEvidence(opts, { ok: false, generationId: "", expectedDigest: "", reason: "corrupt_current_pointer", checkedAt, verifierRev });
    return res;
  }

  const implicitTestOverride = resolved.source === "override" && process.env.CCAPP_TEST === "1"
    && Boolean(process.env.CCAPP_CODEX_BIN || process.env.CCAPP_CODEX)
    && !opts.home && !opts.installDir && !opts.binPath && !opts.recheck && !opts.force && !expected;
  if (opts.allowUnsealedOverride === true || implicitTestOverride) {
    let binSt = null;
    try {
      const lst = fs.lstatSync(binPath, { bigint: true });
      if (lst.isSymbolicLink()) { CODEX_SEAL_CACHE.delete(binPath); return buildResult(false, "missing_or_invalid_binary", "", "test_override"); }
      if (lst.isFile()) binSt = statSig(lst);
    } catch { /* 测试桩未落盘 */ }
    const result = buildResult(true, "", "", "test_override", false, "");
    CODEX_SEAL_CACHE.set(binPath, { mode: "test_override", binSt, statePath: "", stateSt: null, ptrPath: "", ptrSt: null, generationId, expected: "", level, verifierRev, require16k, result });
    return result;
  }

  let lst;
  try { lst = binPath ? fs.lstatSync(binPath, { bigint: true }) : null; } catch { /* 二进制路径不可访问 */ lst = null; }
  if (!lst || lst.isSymbolicLink() || !lst.isFile() || lst.size < 64n) {
    CODEX_SEAL_CACHE.delete(binPath);
    const res = buildResult(false, "missing_or_invalid_binary", "", "sealed", level === "full" || matchingPrevFail, level === "full" ? "missing_or_invalid_binary" : (prevEv?.reason || ""));
    if (level === "full") writeVerifyEvidence(opts, { ok: false, generationId, expectedDigest: expected, reason: "missing_or_invalid_binary", checkedAt, verifierRev });
    return res;
  }

  const curBinSt = statSig(lst);
  const curStateSt = statRegularBigInt(statePath);
  const manifestPath = resolved.source === "generation" ? (resolved.manifestPath || "") : "";
  const curManSt = manifestPath ? statRegularBigInt(manifestPath) : null;
  const noticeLicensePath = resolved.noticesDir ? path.join(resolved.noticesDir, "LICENSE") : "";
  const curNoticeSt = noticeLicensePath ? statRegularBigInt(noticeLicensePath) : null;
  const ptrPath = resolved.source === "generation" ? codexCurrentPathFile(opts) : "";
  const curPtrSt = ptrPath ? statRegularBigInt(ptrPath) : null;

  if (!opts.recheck && expected && level === "full" && !opts.publicKeyPem && !opts.publicKey) {
    const cached = CODEX_SEAL_CACHE.get(binPath);
    if (cached && cached.mode === "sealed" && cached.result?.ok && cached.level === level && cached.verifierRev === verifierRev
      && cached.require16k === require16k && cached.generationId === generationId && cached.expected === expected
      && sameStat(cached.binSt, curBinSt) && cached.statePath === statePath && sameStat(cached.stateSt, curStateSt)
      && cached.manifestPath === manifestPath && sameStat(cached.manSt, curManSt)
      && cached.noticeLicensePath === noticeLicensePath && sameStat(cached.noticeSt, curNoticeSt)
      && cached.ptrPath === ptrPath && sameStat(cached.ptrSt, curPtrSt)) {
      return cached.result;
    }
  }

  let fd = null;
  try {
    fd = fs.openSync(binPath, fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0));
    const fst = fs.fstatSync(fd, { bigint: true });
    if (!fst.isFile() || fst.dev !== lst.dev || fst.ino !== lst.ino || fst.size < 64n) {
      CODEX_SEAL_CACHE.delete(binPath);
      return buildResult(false, "missing_or_invalid_binary", "", "sealed", matchingPrevFail, prevEv?.reason || "");
    }
    const elfCheck = inspectElf64Aarch64Fd(fd, fst.size, { require16k });
    if (!elfCheck.ok) {
      CODEX_SEAL_CACHE.delete(binPath);
      if (level === "full") writeVerifyEvidence(opts, { ok: false, generationId, expectedDigest: expected, reason: elfCheck.reason, checkedAt, verifierRev });
      return buildResult(false, elfCheck.reason, "", "sealed", level === "full" || matchingPrevFail, level === "full" ? elfCheck.reason : (prevEv?.reason || ""));
    }
    if (!expected) {
      CODEX_SEAL_CACHE.delete(binPath);
      if (level === "full") writeVerifyEvidence(opts, { ok: false, generationId, expectedDigest: "", reason: "missing_install_seal", checkedAt, verifierRev });
      return buildResult(false, "missing_install_seal", "", "sealed", level === "full" || matchingPrevFail, level === "full" ? "missing_install_seal" : (prevEv?.reason || ""));
    }
    // 快检：只说明结构可见，绝不清除 full 失败证据！
    if (level === "quick") {
      return buildResult(true, "", "", "sealed", matchingPrevFail, prevEv?.reason || "");
    }
    const buf = Buffer.allocUnsafe(65536);
    const hash = crypto.createHash("sha256");
    for (let pos = 0, n; (n = fs.readSync(fd, buf, 0, buf.length, pos)) > 0; pos += n) hash.update(buf.subarray(0, n));
    const fstAfter = fs.fstatSync(fd, { bigint: true });
    const verifiedBinSt = statSig(fst);
    if (!sameStat(verifiedBinSt, statSig(fstAfter))) {
      CODEX_SEAL_CACHE.delete(binPath);
      return buildResult(false, "concurrent_modification", "", "sealed", matchingPrevFail, prevEv?.reason || "");
    }
    const actual = hash.digest("hex");
    if (!sha256TimingSafeEqual(actual, expected)) {
      CODEX_SEAL_CACHE.delete(binPath);
      writeVerifyEvidence(opts, { ok: false, generationId, expectedDigest: expected, actualDigest: actual, reason: "sha256_mismatch", checkedAt, verifierRev });
      return buildResult(false, "sha256_mismatch", actual, "sealed", true, "sha256_mismatch");
    }
    if (resolved.source === "generation") {
      const metaCheck = verifyGenerationMetadataSeal(resolved, expected, opts);
      if (!metaCheck.ok) {
        CODEX_SEAL_CACHE.delete(binPath);
        writeVerifyEvidence(opts, { ok: false, generationId, expectedDigest: expected, actualDigest: actual, reason: metaCheck.reason, checkedAt, verifierRev });
        return buildResult(false, metaCheck.reason, actual, "sealed", true, metaCheck.reason);
      }
    }
    // 只有同代同摘要且元数据完备的 full 校验通过才清除先前 full 失败证据
    clearVerifyEvidence(opts);
    const result = buildResult(true, "", actual, "sealed", false, "");
    CODEX_SEAL_CACHE.set(binPath, {
      mode: "sealed", binSt: verifiedBinSt, statePath, stateSt: statRegularBigInt(statePath),
      manifestPath, manSt: statRegularBigInt(manifestPath),
      noticeLicensePath, noticeSt: statRegularBigInt(noticeLicensePath),
      ptrPath, ptrSt: curPtrSt, generationId, expected, level, verifierRev, require16k, result,
    });
    return result;
  } catch { /* 读取或校验过程 I/O 异常按 fail-closed 拒放 */
    CODEX_SEAL_CACHE.delete(binPath);
    return buildResult(false, "missing_or_invalid_binary", "", "sealed", matchingPrevFail, prevEv?.reason || "");
  } finally {
    if (fd !== null) { try { fs.closeSync(fd); } catch { /* 关闭只读封签句柄忽略 */ } }
  }
}

export function verifyCodexBinarySeal(opts = {}) {
  return verifyCodexGeneration({ ...opts, level: opts.level || "full" });
}

export function codexSealStillValid(opts = {}) {
  const binPath = codexBinaryPath(opts);
  const entry = CODEX_SEAL_CACHE.get(binPath);
  if (!entry || !entry.result?.ok) return false;
  if (entry.mode === "test_override") {
    if (!entry.binSt) return true;
    const cur = statRegularBigInt(binPath);
    if (!sameStat(cur, entry.binSt)) { CODEX_SEAL_CACHE.delete(binPath); return false; }
    return true;
  }
  const curBin = statRegularBigInt(binPath);
  if (!sameStat(curBin, entry.binSt)) { CODEX_SEAL_CACHE.delete(binPath); return false; }
  const curState = statRegularBigInt(entry.statePath);
  if (!sameStat(curState, entry.stateSt)) { CODEX_SEAL_CACHE.delete(binPath); return false; }
  if (entry.manifestPath) {
    const curMan = statRegularBigInt(entry.manifestPath);
    if (!sameStat(curMan, entry.manSt)) { CODEX_SEAL_CACHE.delete(binPath); return false; }
  }
  if (entry.noticeLicensePath) {
    const curNot = statRegularBigInt(entry.noticeLicensePath);
    if (!sameStat(curNot, entry.noticeSt)) { CODEX_SEAL_CACHE.delete(binPath); return false; }
  }
  if (entry.ptrPath) {
    const curPtr = statRegularBigInt(entry.ptrPath);
    if (!sameStat(curPtr, entry.ptrSt)) { CODEX_SEAL_CACHE.delete(binPath); return false; }
  }
  return true;
}

export function invalidateCodexSealCache(binPath) {
  if (binPath) CODEX_SEAL_CACHE.delete(binPath);
  else CODEX_SEAL_CACHE.clear();
}

export function _resetCodexSealCacheForTest() {
  CODEX_SEAL_CACHE.clear();
}
