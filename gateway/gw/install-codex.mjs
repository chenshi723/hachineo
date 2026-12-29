// ─────────────────────────────────────────────────────────────────────
//  install-codex.mjs —— Codex 分代事务安装协调器、崩溃恢复、旧布局迁移、GC 与卸载（L1 非引擎模块）
//
//  规则 #5 隔离墙：非引擎模块，仅依赖 node:*、./config.mjs、./provider-util.mjs 及 ./install-codex-*.mjs。
// ─────────────────────────────────────────────────────────────────────
import { spawnSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { log } from "./config.mjs";
import { sha256TimingSafeEqual } from "./provider-util.mjs";
import {
  GEN_ID_RE,
  SHA256_HEX_RE,
  VERIFIER_REV,
  acquireCodexInstallLock,
  acquireGenerationLease,
  codexCurrentPathFile,
  codexDlCacheDir,
  codexInstallDir,
  codexLastHealthyPath,
  codexLockFile,
  codexStagingDir,
  codexStatePath,
  codexTxPath,
  codexUninstallIntentPath,
  codexVersionBinaryPath,
  codexVersionDir,
  codexVersionManifestPath,
  codexVersionNoticesDir,
  codexVersionReceiptPath,
  codexVersionsDir,
  computeGenerationId,
  fsyncDirSafe,
  inspectLegacyCodexLayout,
  isValidGenerationId,
  listActiveLeases,
  readCurrentGenerationPointer,
  releaseGenerationLease,
  verifyCoordinatorFence,
  writeCurrentPointerAtomic,
  writeFileFsyncAtomic,
} from "./install-codex-gen.mjs";
import {
  _resetCodexSealCacheForTest,
  codexBinaryPath,
  codexSealStillValid,
  inspectElf64Aarch64File,
  invalidateCodexSealCache,
  isCodexInstalled,
  readCodexInstallState,
  resolveCodexGeneration,
  verifyCodexBinarySeal,
  verifyCodexGeneration,
  verifyElf64Aarch64Header,
} from "./install-codex-seal.mjs";
import {
  CODEX_MANIFEST_PUBKEY_PEM,
  CODEX_REPO,
  DEFAULT_CODEX_RELEASE_BASE,
  DEFAULT_CONCURRENCY,
  DEFAULT_IDLE_TIMEOUT_MS,
  canonicalManifestPayload,
  decompressZstdWithDualSha256,
  downloadChunkedWithResume,
  estimateInstallRequiredBytes,
  fetchCodexManifest,
  getAvailableDiskBytes,
  inspectReusablePartBytes,
  loadLocalCodexManifest,
  makeInstallErr,
  parseAndVerifyCodexManifest,
  preflightInstallSpace,
} from "./install-codex-dl.mjs";

export {
  CODEX_MANIFEST_PUBKEY_PEM,
  CODEX_REPO,
  DEFAULT_CODEX_RELEASE_BASE,
  DEFAULT_CONCURRENCY,
  DEFAULT_IDLE_TIMEOUT_MS,
  GEN_ID_RE,
  VERIFIER_REV,
  _resetCodexSealCacheForTest,
  acquireCodexInstallLock,
  acquireGenerationLease,
  canonicalManifestPayload,
  codexBinaryPath,
  codexCurrentPathFile,
  codexDlCacheDir,
  codexInstallDir,
  codexLockFile,
  codexSealStillValid,
  codexStatePath,
  computeGenerationId,
  decompressZstdWithDualSha256,
  downloadChunkedWithResume,
  estimateInstallRequiredBytes,
  fetchCodexManifest,
  getAvailableDiskBytes,
  inspectLegacyCodexLayout,
  inspectReusablePartBytes,
  isCodexInstalled,
  isValidGenerationId,
  listActiveLeases,
  loadLocalCodexManifest,
  parseAndVerifyCodexManifest,
  preflightInstallSpace,
  readCodexInstallState,
  readCurrentGenerationPointer,
  releaseGenerationLease,
  resolveCodexGeneration,
  verifyCodexBinarySeal,
  verifyCodexGeneration,
  verifyElf64Aarch64Header,
};

function readJsonOrNull(fp) {
  try { return JSON.parse(fs.readFileSync(fp, "utf8")); } catch { /* JSON 缺失或损坏按空处理 */ return null; }
}

function writeTx(opts, tx) {
  writeFileFsyncAtomic(codexTxPath(opts), JSON.stringify(tx, null, 2) + "\n", { mode: 0o600 });
}

function buildNoticeFiles(generationId, manifest) {
  const rawManifest = manifest.raw ? manifest.raw : { ...manifest };
  const licenseText = `${rawManifest.license || "Apache-2.0"}\n`;
  const modText = `generationId=${generationId}\nversion=${manifest.version}\n`;
  const noticeDigests = {
    LICENSE: crypto.createHash("sha256").update(licenseText, "utf8").digest("hex"),
    "MODIFICATIONS.txt": crypto.createHash("sha256").update(modText, "utf8").digest("hex"),
  };
  return { rawManifest, licenseText, modText, noticeDigests };
}

function writeGenerationMetadataInPlace(opts, generationId, finalBin, manifest, ext) {
  const genDir = codexVersionDir(opts, generationId);
  const manifestPath = codexVersionManifestPath(opts, generationId);
  const receiptPath = codexVersionReceiptPath(opts, generationId);
  const noticesDir = codexVersionNoticesDir(opts, generationId);
  const { rawManifest, licenseText, modText, noticeDigests } = buildNoticeFiles(generationId, manifest);

  fs.mkdirSync(noticesDir, { recursive: true });
  writeFileFsyncAtomic(manifestPath, JSON.stringify(rawManifest, null, 2) + "\n", { mode: 0o600 });
  writeFileFsyncAtomic(path.join(noticesDir, "LICENSE"), licenseText, { mode: 0o644 });
  writeFileFsyncAtomic(path.join(noticesDir, "MODIFICATIONS.txt"), modText, { mode: 0o644 });
  fsyncDirSafe(noticesDir);

  const receipt = {
    generationId,
    version: manifest.version,
    tag: manifest.tag || manifest.version,
    codexVersion: manifest.codexVersion || "",
    asset: manifest.asset,
    binPath: finalBin,
    sha256Zst: ext.sha256Zst,
    sha256Bin: ext.sha256Bin,
    bytesZst: ext.bytesZst,
    bytesBin: ext.bytesBin,
    verifierRev: VERIFIER_REV,
    noticeDigests,
    ...(Array.isArray(manifest.patches) && manifest.patches.length ? { patches: manifest.patches } : {}),
    ...(manifest.capabilities && typeof manifest.capabilities === "object" ? { capabilities: manifest.capabilities } : {}),
    manifestVerified: Boolean(manifest.signature || typeof opts.verifySignature === "function"),
    installedAt: new Date().toISOString(),
  };
  writeFileFsyncAtomic(receiptPath, JSON.stringify(receipt, null, 2) + "\n", { mode: 0o600 });
  fsyncDirSafe(genDir);
  return { genDir, finalBin, manifestPath, receiptPath, noticesDir };
}

function materializeGenerationDir(opts, generationId, stagedBinPath, manifest, ext) {
  const genDir = codexVersionDir(opts, generationId);
  const finalBin = codexVersionBinaryPath(opts, generationId);

  let existingBinOk = false;
  try {
    const st = fs.lstatSync(finalBin);
    if (!st.isSymbolicLink() && st.isFile() && st.size >= 64) {
      const existingSha = crypto.createHash("sha256").update(fs.readFileSync(finalBin)).digest("hex");
      existingBinOk = sha256TimingSafeEqual(existingSha, manifest.sha256Bin)
        && inspectElf64Aarch64File(finalBin, { require16k: opts.require16k === true }).ok;
    }
  } catch { /* 尚无现有代二进制 */ }

  if (existingBinOk) {
    const curCheck = verifyCodexGeneration({
      binPath: finalBin, level: "full", recheck: true, require16k: opts.require16k === true,
      ...(opts.publicKeyPem ? { publicKeyPem: opts.publicKeyPem } : {}),
      ...(opts.publicKey ? { publicKey: opts.publicKey } : {}),
    });
    try { fs.rmSync(stagedBinPath, { force: true }); } catch { /* 清理多余暂存忽略 */ }
    if (curCheck.ok) {
      return {
        genDir, finalBin,
        manifestPath: codexVersionManifestPath(opts, generationId),
        receiptPath: codexVersionReceiptPath(opts, generationId),
        noticesDir: codexVersionNoticesDir(opts, generationId),
      };
    }
    // 同代二进制完好但 receipt/manifest/notices 缺失或损坏：原地原子修补元数据，绝不删除运行中二进制
    const repaired = writeGenerationMetadataInPlace(opts, generationId, finalBin, manifest, ext);
    invalidateCodexSealCache(finalBin);
    return repaired;
  }

  if (fs.existsSync(genDir)) {
    if (listActiveLeases(opts).some((l) => l.generationId === generationId)) {
      throw makeInstallErr("ERR_GENERATION_LEASED", `Generation ${generationId} has active leases; refusing destructive replacement`);
    }
    fs.rmSync(genDir, { recursive: true, force: true });
  }

  fs.mkdirSync(path.dirname(finalBin), { recursive: true });
  fs.renameSync(stagedBinPath, finalBin);
  fs.chmodSync(finalBin, 0o755);
  fsyncDirSafe(path.dirname(finalBin));
  const out = writeGenerationMetadataInPlace(opts, generationId, finalBin, manifest, ext);

  // 读回核验二进制与收据一致
  const backSha = crypto.createHash("sha256").update(fs.readFileSync(finalBin)).digest("hex");
  if (!sha256TimingSafeEqual(backSha, manifest.sha256Bin)) {
    throw makeInstallErr("ERR_READBACK_MISMATCH", "Staged generation binary read-back mismatch");
  }
  return out;
}

function runVersionSubprocessProbe(binaryPath, opts = {}) {
  const shouldExec = opts.execProbe === true || process.env.CCAPP_CODEX_EXEC_PROBE === "1" || process.env.CCAPP_TEST !== "1";
  if (!shouldExec) return { ok: true, reason: "" };
  const execMode = String(process.env.CCAPP_EXEC || "").trim();
  const staticRun = String(opts.staticRun || process.env.CCAPP_STATIC_RUN || "").trim();
  let executable = false;
  try { fs.accessSync(binaryPath, fs.constants.X_OK); executable = true; } catch { executable = false; }
  const useStatic = Boolean(staticRun && (execMode === "loader" || !executable || (execMode === "" && staticRun)));
  const cmd = useStatic ? staticRun : binaryPath;
  const args = useStatic ? ["--ccapp-static-exec", binaryPath, "--", "codex", "--version"] : ["--version"];
  const res = spawnSync(cmd, args, {
    encoding: "utf8",
    timeout: Number(opts.probeTimeoutMs) || 10_000,
    env: { ...process.env, ...(useStatic ? { STATIC_RUN_TARGET_ELF: binaryPath } : {}) },
  });
  if (res.error) return { ok: false, reason: `probe_exec_error:${res.error.code || res.error.message}` };
  if (res.status !== 0) return { ok: false, reason: `probe_exit_${res.status ?? "signal"}` };
  return { ok: true, reason: "" };
}

/** 构造生产提交前探测（preCommitProbe）与提交后健康校验（healthCheck） */
export function createCodexInstallProbes(opts = {}) {
  const preCommitProbe = async ({ binaryPath, manifest }) => {
    const elf = inspectElf64Aarch64File(binaryPath, { require16k: opts.require16k === true });
    if (!elf.ok) return { ok: false, reason: elf.reason };
    try {
      const actual = crypto.createHash("sha256").update(fs.readFileSync(binaryPath)).digest("hex");
      if (!sha256TimingSafeEqual(actual, String(manifest?.sha256Bin || ""))) return { ok: false, reason: "sha256_mismatch" };
    } catch { return { ok: false, reason: "missing_or_invalid_binary" }; }
    return runVersionSubprocessProbe(binaryPath, opts);
  };
  const healthCheck = async ({ binaryPath }) => {
    const v = verifyCodexGeneration({
      home: opts.home, installDir: opts.installDir, level: "full", recheck: true,
      require16k: opts.require16k === true,
      ...(opts.publicKeyPem ? { publicKeyPem: opts.publicKeyPem } : {}),
      ...(opts.publicKey ? { publicKey: opts.publicKey } : {}),
    });
    if (!v.ok) return { ok: false, reason: v.reason || "verify_failed" };
    return runVersionSubprocessProbe(binaryPath, opts);
  };
  return { preCommitProbe, healthCheck };
}

/** 回收非保留且无活跃租约的旧代（始终保留当前生效代、上一健康代及全部存活租约代） */
export function gcCodexGenerations(opts = {}) {
  const versionsDir = codexVersionsDir(opts);
  const removed = [];
  if (!fs.existsSync(versionsDir)) return removed;
  const keep = new Set();
  const ptr = readCurrentGenerationPointer(opts);
  if (ptr.ok) keep.add(ptr.generationId);
  const lh = readJsonOrNull(codexLastHealthyPath(opts));
  if (isValidGenerationId(lh?.currentGenerationId)) keep.add(lh.currentGenerationId);
  if (isValidGenerationId(lh?.previousGenerationId)) keep.add(lh.previousGenerationId);
  for (const lease of listActiveLeases(opts)) keep.add(lease.generationId);

  for (const ent of fs.readdirSync(versionsDir, { withFileTypes: true })) {
    if (!ent.isDirectory() || keep.has(ent.name)) continue;
    try { fs.rmSync(path.join(versionsDir, ent.name), { recursive: true, force: true }); removed.push(ent.name); }
    catch { /* GC 删除单代失败忽略 */ }
  }
  return removed;
}

/** 端到端分代事务安装：协调锁 → 验签清单 → 空间预检 → staging 下载解压 → 落盘不可变代 → 原子切换 current.path → 健康探测/回滚 → 租约保护 GC */
export async function installCodexBinary(opts = {}) {
  const operationId = String(opts.operationId || `op-${Date.now()}-${crypto.randomBytes(4).toString("hex")}`);
  if (!verifyCoordinatorFence(opts)) throw makeInstallErr("ERR_COORDINATOR_LOST", "Install coordinator is not alive");
  const lock = acquireCodexInstallLock({ ...opts, operationId });
  const stagingOpDir = path.join(codexStagingDir(opts), operationId);

  try {
    const localDir = typeof opts.localDir === "string" && opts.localDir.trim() ? opts.localDir.trim() : "";
    opts.onStage?.("manifest", { operationId, local: Boolean(localDir) });
    const localSrc = localDir ? await loadLocalCodexManifest(localDir, opts) : null;
    const manifest = localSrc ? localSrc.manifest : (opts.manifest || await fetchCodexManifest(opts));
    const generationId = computeGenerationId(manifest);
    const oldPtr = readCurrentGenerationPointer(opts);
    const oldGenId = oldPtr.ok ? oldPtr.generationId : "";

    // 同一代且完整校验健康 -> 无写入幂等返回
    if (!opts.force && oldGenId === generationId) {
      const curVerify = verifyCodexGeneration({ ...opts, level: "full", recheck: true });
      if (curVerify.ok) {
        return {
          ok: true, alreadyInstalled: true, operationId, phase: "committed", generationId,
          version: manifest.version, tag: manifest.tag || manifest.version, codexVersion: manifest.codexVersion || "",
          binPath: curVerify.binPath, bytesZst: manifest.sizeZst || 0, bytesBin: manifest.sizeBin || 0,
          sha256Zst: manifest.sha256Zst, sha256Bin: manifest.sha256Bin, mode: "cached", chunks: 0, retries: 0, retryable: false,
        };
      }
    }

    let srcZstPath = "";
    let dl;
    if (localSrc) {
      preflightInstallSpace(opts, { sizeZst: 0, sizeBin: manifest.sizeBin || Math.ceil(localSrc.bytesZst * 3), reusablePartBytes: 0 });
      fs.mkdirSync(stagingOpDir, { recursive: true });
      writeTx(opts, { operationId, engine: "codex", oldId: oldGenId, nextId: generationId, phase: "staging", expectedDigest: manifest.sha256Bin, createdAt: Date.now(), lastError: "" });
      srcZstPath = localSrc.zstPath;
      dl = { path: srcZstPath, bytes: localSrc.bytesZst, mode: "local", chunks: 0, retries: 0 };
    } else {
      // 持久化下载缓存放到 dl-cache/<genId前16位>/，跨重试保留 .part 断点续传（绝不因 staging 清理归零）
      const cachedZst = path.join(codexDlCacheDir(opts), generationId.slice(0, 16), manifest.asset);
      const reusable = inspectReusablePartBytes(cachedZst, manifest.sha256Zst);
      // 空间增量预检：空间不足直接报错，绝不删旧代换空间
      preflightInstallSpace(opts, { sizeZst: manifest.sizeZst || 0, sizeBin: manifest.sizeBin || 0, reusablePartBytes: reusable });
      fs.mkdirSync(stagingOpDir, { recursive: true });
      writeTx(opts, { operationId, engine: "codex", oldId: oldGenId, nextId: generationId, phase: "staging", expectedDigest: manifest.sha256Bin, createdAt: Date.now(), lastError: "" });
      let cachedComplete = null;
      try {
        const cst = fs.lstatSync(cachedZst);
        if (!cst.isSymbolicLink() && cst.isFile() && cst.size > 0 && (!manifest.sizeZst || cst.size === manifest.sizeZst)) cachedComplete = cst.size;
      } catch { /* 无已下完的完整缓存 */ }
      if (cachedComplete !== null) {
        opts.onProgress?.({ received: cachedComplete, total: cachedComplete, mode: "resumed" });
        dl = { path: cachedZst, bytes: cachedComplete, mode: "resumed", chunks: 0, retries: 0 };
      } else {
        opts.onStage?.("download", { operationId, version: manifest.version, asset: manifest.asset, sizeZst: manifest.sizeZst });
        dl = await downloadChunkedWithResume(manifest.url, cachedZst, {
          ...opts, expectedSha256: manifest.sha256Zst, expectedLength: manifest.sizeZst || 0,
        });
      }
      srcZstPath = cachedZst;
      preflightInstallSpace(opts, { sizeZst: 0, sizeBin: manifest.sizeBin || Math.ceil(dl.bytes * 3), reusablePartBytes: 0 });
    }

    opts.onStage?.("decompress", { operationId, version: manifest.version, bytesZst: dl.bytes });
    const stagedBin = path.join(stagingOpDir, "codex.bin");
    let ext;
    try {
      ext = await decompressZstdWithDualSha256(srcZstPath, stagedBin, {
        sha256Zst: manifest.sha256Zst, sha256Bin: manifest.sha256Bin,
        maxBytesZst: manifest.sizeZst || 0, maxBytesBin: manifest.sizeBin || 0,
      }, opts);
    } catch (err) {
      if (!localSrc && (err?.code === "ERR_SHA256_MISMATCH" || err?.code === "ERR_SIZE_LIMIT_EXCEEDED")) {
        try { fs.rmSync(srcZstPath, { force: true }); } catch { /* 清理损坏下载缓存以便下次重试重下 */ }
      }
      throw err;
    }

    const mat = materializeGenerationDir(opts, generationId, stagedBin, manifest, ext);
    writeTx(opts, { operationId, engine: "codex", oldId: oldGenId, nextId: generationId, phase: "candidate_ready", expectedDigest: manifest.sha256Bin, createdAt: Date.now(), lastError: "" });
    if (opts._injectFault === "crash_before_pointer_swap") throw makeInstallErr("ERR_INJECTED_CRASH", "Injected crash_before_pointer_swap");

    if (typeof opts.preCommitProbe === "function") {
      const probeOk = await opts.preCommitProbe({ generationId, binaryPath: mat.finalBin, manifest });
      if (!probeOk?.ok) throw makeInstallErr("ERR_PRECOMMIT_PROBE_FAILED", probeOk?.reason || "Pre-commit probe failed");
    }

    // 提交前复核锁归属与协调器存活围栏
    if (!verifyCoordinatorFence(opts) || (lock.verifyOwnership && !lock.verifyOwnership())) {
      throw makeInstallErr("ERR_COORDINATOR_LOST", "Coordinator lost or lock ownership changed before commit");
    }

    writeTx(opts, { operationId, engine: "codex", oldId: oldGenId, nextId: generationId, phase: "committing", expectedDigest: manifest.sha256Bin, createdAt: Date.now(), lastError: "" });
    writeCurrentPointerAtomic(opts, generationId, { injectFail: opts._injectFault || "" });

    // 测试覆写路径兼容：仅在 CCAPP_TEST=1 且调用方通过 CCAPP_CODEX_BIN 指定自定义测试路径时镜像一份已校验二进制
    let effectiveBinPath = mat.finalBin;
    if (process.env.CCAPP_TEST === "1" && !opts.home && !opts.installDir && !opts.binPath && process.env.CCAPP_CODEX_BIN) {
      const overrideBin = path.resolve(process.env.CCAPP_CODEX_BIN);
      if (overrideBin !== mat.finalBin) {
        fs.mkdirSync(path.dirname(overrideBin), { recursive: true });
        fs.copyFileSync(mat.finalBin, overrideBin);
        fs.chmodSync(overrideBin, 0o755);
        effectiveBinPath = overrideBin;
      }
    }

    // 首启隔离健康探测：失败时仅在数据兼容且旧代健康时自动回滚
    if (typeof opts.healthCheck === "function") {
      const hc = await opts.healthCheck({ generationId, binaryPath: mat.finalBin, manifest });
      if (!hc?.ok) {
        if (opts.dataFormatCompatible === false) {
          writeTx(opts, { operationId, engine: "codex", oldId: oldGenId, nextId: generationId, phase: "rollback_blocked", expectedDigest: manifest.sha256Bin, createdAt: Date.now(), lastError: "rollback_incompatible" });
          throw makeInstallErr("ERR_ROLLBACK_INCOMPATIBLE", "Health check failed and data format is incompatible for rollback");
        }
        if (oldGenId && isValidGenerationId(oldGenId)) {
          writeCurrentPointerAtomic(opts, oldGenId);
          invalidateCodexSealCache();
          writeTx(opts, { operationId, engine: "codex", oldId: oldGenId, nextId: generationId, phase: "rolled_back", expectedDigest: manifest.sha256Bin, createdAt: Date.now(), lastError: hc?.reason || "health_check_failed" });
          throw makeInstallErr("ERR_HEALTH_CHECK_FAILED", `Health check failed (${hc?.reason || "unknown"}), rolled back to ${oldGenId}`, { rolledBackTo: oldGenId });
        }
        throw makeInstallErr("ERR_HEALTH_CHECK_FAILED", `Health check failed (${hc?.reason || "unknown"})`);
      }
    }

    const prevLh = readJsonOrNull(codexLastHealthyPath(opts));
    const prevHealthy = (oldGenId && oldGenId !== generationId) ? oldGenId : (isValidGenerationId(prevLh?.previousGenerationId) && prevLh.previousGenerationId !== generationId ? prevLh.previousGenerationId : "");
    writeFileFsyncAtomic(codexLastHealthyPath(opts), JSON.stringify({ currentGenerationId: generationId, previousGenerationId: prevHealthy, updatedAt: Date.now() }, null, 2) + "\n", { mode: 0o600 });
    try { fs.rmSync(codexUninstallIntentPath(opts), { force: true }); } catch { /* 清理旧卸载意图忽略 */ }
    writeTx(opts, { operationId, engine: "codex", oldId: oldGenId, nextId: generationId, phase: "committed", expectedDigest: manifest.sha256Bin, createdAt: Date.now(), lastError: "" });
    invalidateCodexSealCache();
    gcCodexGenerations(opts);
    if (opts.keepArchive !== true) {
      try { fs.rmSync(codexDlCacheDir(opts), { recursive: true, force: true }); } catch { /* 清理已完成下载缓存忽略 */ }
    }
    opts.onStage?.("done", { operationId, version: manifest.version, generationId, binPath: effectiveBinPath });
    log(`[install-codex] Codex ${manifest.version} 分代提交完成 (${generationId.slice(0, 12)}, ${dl.mode}, ${ext.bytesBin} B)`);
    return {
      ok: true, alreadyInstalled: false, operationId, phase: "committed", generationId,
      version: manifest.version, tag: manifest.tag || manifest.version, codexVersion: manifest.codexVersion || "",
      binPath: effectiveBinPath, bytesZst: ext.bytesZst, bytesBin: ext.bytesBin,
      sha256Zst: ext.sha256Zst, sha256Bin: ext.sha256Bin, mode: dl.mode, chunks: dl.chunks, retries: dl.retries, retryable: false,
    };
  } finally {
    if (opts.keepArchive !== true) fs.rmSync(stagingOpDir, { recursive: true, force: true });
    lock.release();
  }
}

/** 崩溃恢复：按 uninstall-intent / current.path 实际字节 / last-healthy.json 复验，绝不选"目录里最新的" */
export async function recoverCodexInstallTx(opts = {}) {
  const lock = acquireCodexInstallLock({ ...opts, operationId: `recover-${Date.now()}` });
  try {
    const uninstPath = codexUninstallIntentPath(opts);
    if (fs.existsSync(uninstPath)) {
      await performUninstallLocked(opts);
      return { ok: true, uninstalled: true, activeGenerationId: "", recoveredPhase: "uninstalled", repairRequired: false };
    }
    const ptr = readCurrentGenerationPointer(opts);
    const tx = readJsonOrNull(codexTxPath(opts));
    if (tx && tx.phase === "rollback_blocked") {
      return {
        ok: false,
        uninstalled: false,
        activeGenerationId: ptr.ok ? ptr.generationId : "",
        phase: "rollback_blocked",
        recoveredPhase: "rollback_blocked",
        repairRequired: true,
        reason: tx.lastError || "rollback_incompatible",
      };
    }
    if (ptr.ok) {
      const v = verifyCodexGeneration({ ...opts, level: "full", recheck: true });
      if (v.ok) {
        if (tx && tx.phase === "committing" && tx.nextId === ptr.generationId) {
          const prevHealthy = isValidGenerationId(tx.oldId) && tx.oldId !== ptr.generationId ? tx.oldId : "";
          writeFileFsyncAtomic(codexLastHealthyPath(opts), JSON.stringify({ currentGenerationId: ptr.generationId, previousGenerationId: prevHealthy, updatedAt: Date.now() }, null, 2) + "\n", { mode: 0o600 });
          writeTx(opts, { ...tx, phase: "committed", recoveredAt: Date.now() });
        }
        return { ok: true, uninstalled: false, activeGenerationId: ptr.generationId, recoveredPhase: "committed", repairRequired: false };
      }
    }
    // 当前指针损坏或当前代不健康：仅复验 last-healthy.json 中明确记录的候选，绝不遍历目录挑最新
    const lh = readJsonOrNull(codexLastHealthyPath(opts));
    const candidates = [lh?.previousGenerationId, lh?.currentGenerationId].filter((id, i, a) => isValidGenerationId(id) && a.indexOf(id) === i && id !== ptr.generationId);
    for (const cand of candidates) {
      const candBin = codexVersionBinaryPath(opts, cand);
      const candReceipt = readJsonOrNull(codexVersionReceiptPath(opts, cand));
      const exp = String(candReceipt?.sha256Bin || "").toLowerCase();
      if (!fs.existsSync(candBin) || !SHA256_HEX_RE.test(exp)) continue;
      const elf = inspectElf64Aarch64File(candBin, { require16k: opts.require16k === true });
      if (!elf.ok) continue;
      const actual = crypto.createHash("sha256").update(fs.readFileSync(candBin)).digest("hex");
      if (sha256TimingSafeEqual(actual, exp) && opts.dataFormatCompatible !== false) {
        writeCurrentPointerAtomic(opts, cand);
        invalidateCodexSealCache();
        return { ok: true, uninstalled: false, activeGenerationId: cand, recoveredPhase: "rolled_back", repairRequired: false };
      }
    }
    return { ok: false, uninstalled: false, activeGenerationId: "", recoveredPhase: "repair_required", repairRequired: true };
  } finally {
    lock.release();
  }
}

/** 旧扁平布局迁移：仅当提供可信已验签清单且真实二进制 sha256 匹配时才导入，否则保留原件绝不伪造收据 */
export async function migrateLegacyCodexLayout(opts = {}) {
  const inv = inspectLegacyCodexLayout(opts);
  if (inv.hasCurrentPointer) return { imported: false, reason: inv.currentPointerValid ? "already_generational" : "corrupt_current_pointer" };
  if (!inv.hasLegacyBinary) return { imported: false, reason: "no_legacy_binary" };
  if (!opts.trustedManifest) return { imported: false, reason: "unverifiable_legacy", legacyBinPath: inv.legacyBinPath };

  const lock = acquireCodexInstallLock({ ...opts, operationId: `migrate-${Date.now()}` });
  try {
    const manifest = await parseAndVerifyCodexManifest(opts.trustedManifest, { ...opts, requireSignature: true });
    if (!sha256TimingSafeEqual(inv.actualSha256, manifest.sha256Bin)) {
      return { imported: false, reason: "legacy_digest_mismatch", legacyBinPath: inv.legacyBinPath };
    }
    const elf = inspectElf64Aarch64File(inv.legacyBinPath, { require16k: opts.require16k === true });
    if (!elf.ok) return { imported: false, reason: elf.reason, legacyBinPath: inv.legacyBinPath };
    const generationId = computeGenerationId(manifest);
    const tmpCopy = path.join(codexStagingDir(opts), `migrate-${generationId.slice(0, 12)}.bin`);
    fs.mkdirSync(path.dirname(tmpCopy), { recursive: true });
    fs.copyFileSync(inv.legacyBinPath, tmpCopy);
    const bytesBin = fs.statSync(inv.legacyBinPath).size;
    materializeGenerationDir(opts, generationId, tmpCopy, manifest, { sha256Zst: manifest.sha256Zst, sha256Bin: manifest.sha256Bin, bytesZst: manifest.sizeZst || 0, bytesBin });
    writeCurrentPointerAtomic(opts, generationId);
    writeFileFsyncAtomic(codexLastHealthyPath(opts), JSON.stringify({ currentGenerationId: generationId, previousGenerationId: "", updatedAt: Date.now() }, null, 2) + "\n", { mode: 0o600 });
    invalidateCodexSealCache();
    return { imported: true, generationId, version: manifest.version, binPath: codexVersionBinaryPath(opts, generationId) };
  } finally {
    lock.release();
  }
}

/** 正常启动自动对账与旧扁平布局只读盘点（绝不伪造收据，rollback_blocked 保持阻断） */
export async function reconcileCodexStartup(opts = {}) {
  const tx = readJsonOrNull(codexTxPath(opts));
  const ptr = readCurrentGenerationPointer(opts);
  const hasIntent = fs.existsSync(codexUninstallIntentPath(opts));
  const needsRecover = hasIntent
    || Boolean(tx && ["staging", "committing", "rollback_blocked"].includes(tx.phase))
    || (ptr.exists && (!ptr.ok || !verifyCodexGeneration({ ...opts, level: "full" }).ok));
  let recovery = null;
  if (needsRecover) {
    try { recovery = await recoverCodexInstallTx(opts); }
    catch (err) { recovery = { ok: false, repairRequired: true, recoveredPhase: "busy", error: err?.message || String(err) }; }
  }
  const legacy = inspectLegacyCodexLayout(opts);
  const legacyUnverifiable = Boolean(legacy.hasLegacyBinary && !legacy.hasCurrentPointer);
  return {
    ok: !recovery?.repairRequired,
    recovery,
    legacy,
    legacyUnverifiable,
    legacyBinPath: legacy.legacyBinPath,
    repairRequired: Boolean(recovery?.repairRequired),
  };
}

async function performUninstallLocked(opts = {}) {
  if (opts.filesDir) {
    fs.mkdirSync(opts.filesDir, { recursive: true });
    writeFileFsyncAtomic(path.join(opts.filesDir, ".codex-uninstalled"), "1\n", { mode: 0o600 });
  }
  const ptrFile = codexCurrentPathFile(opts);
  try { fs.rmSync(ptrFile, { force: true }); } catch { /* 清理指针忽略 */ }
  fsyncDirSafe(path.dirname(ptrFile));
  const activeLeaseSet = new Set(listActiveLeases(opts).map((l) => l.generationId));
  const versionsDir = codexVersionsDir(opts);
  if (fs.existsSync(versionsDir)) {
    for (const ent of fs.readdirSync(versionsDir, { withFileTypes: true })) {
      if (ent.isDirectory() && !activeLeaseSet.has(ent.name)) {
        fs.rmSync(path.join(versionsDir, ent.name), { recursive: true, force: true });
      }
    }
  }
  try { fs.rmSync(path.join(codexInstallDir(opts), "bin", "codex"), { force: true }); } catch { /* 清理旧平铺二进制忽略 */ }
  try { fs.rmSync(codexStatePath(opts), { force: true }); } catch { /* 清理旧安装记录忽略 */ }
  try { fs.rmSync(codexLastHealthyPath(opts), { force: true }); } catch { /* 清理健康记录忽略 */ }
  try { fs.rmSync(codexDlCacheDir(opts), { recursive: true, force: true }); } catch { /* 清理下载缓存忽略 */ }
  try { fs.rmSync(codexUninstallIntentPath(opts), { force: true }); } catch { /* 完成卸载后清理意图文件 */ }
  invalidateCodexSealCache();
}

export async function uninstallCodexBinary(opts = {}) {
  const lock = acquireCodexInstallLock({ ...opts, operationId: `uninstall-${Date.now()}` });
  try {
    writeFileFsyncAtomic(codexUninstallIntentPath(opts), JSON.stringify({ operationId: lock.operationId, startedAt: Date.now(), reason: "user_uninstall" }) + "\n", { mode: 0o600 });
    await performUninstallLocked(opts);
    return { ok: true, uninstalled: true };
  } finally {
    lock.release();
  }
}
