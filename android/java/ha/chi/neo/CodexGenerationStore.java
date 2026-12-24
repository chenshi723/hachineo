package ha.chi.neo;

import ha.chi.neo.ui.model.MiniJson;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * S1 分代安装事务存储 + S2.1 统一校验合同（Java 侧）：
 *   - 唯一提交点 .codnexture/current.path（单行 64-hex 受限代 ID，拒绝软链/多行/路径分隔符/越界）；
 *   - 不可变版本目录 .codnexture/versions/<generationId>/{bin/codex, manifest.json, receipt.json, notices/}；
 *   - 统一校验与 Node verifyCodexGeneration 同结论，快检绝不清除 full 失败证据。
 */
final class CodexGenerationStore {
    static final int VERIFIER_REV = 2;
    private static final int GENERATION_ID_LEN = 64;
    private static final long MAX_POINTER_BYTES = 128L;
    private static final Map<String, CacheEntry> VERIFY_CACHE = new ConcurrentHashMap<>();

    private CodexGenerationStore() {}

    @FunctionalInterface
    interface HealthCheck {
        boolean check(File binaryPath);
    }

    record ResolvedGeneration(
        boolean found,
        String generationId,
        File binaryPath,
        File manifestPath,
        File receiptPath,
        File noticesDir,
        Map<String, Object> receipt,
        String source,
        boolean legacy,
        boolean corruptPointer
    ) {}

    record CommitResult(
        boolean ok,
        boolean alreadyInstalled,
        String operationId,
        String generationId,
        String phase,
        String errorCode,
        String message,
        String rolledBackTo
    ) {}

    record VerificationResult(
        boolean ok,
        String generationId,
        String expectedDigest,
        String actualDigest,
        String level,
        String state,
        String reason,
        long checkedAt,
        int verifierRev,
        boolean hasFullFailureEvidence,
        String fullFailureReason
    ) {}

    record GenerationLease(
        String leaseId,
        String generationId,
        long ownerPid,
        String procStartTime,
        File leaseFile
    ) {}

    record RecoveryResult(
        boolean ok,
        String activeGenerationId,
        String recoveredPhase,
        boolean repairRequired,
        boolean uninstalled,
        String message
    ) {}

    record LegacyMigrationResult(
        boolean imported,
        String generationId,
        String reason,
        String message
    ) {}

    private record CacheEntry(
        String generationId,
        String expectedDigest,
        long binSize,
        long binMtime,
        long ptrMtime,
        long receiptMtime,
        String level,
        int verifierRev,
        VerificationResult result
    ) {}

    private enum PointerState { MISSING, CORRUPT, VALID }
    private record PointerInfo(PointerState state, String generationId) {}

    static File codexRootDir(File home) { return new File(home, ".codnexture"); }
    static File currentPathFile(File home) { return new File(codexRootDir(home), "current.path"); }
    static File versionsDir(File home) { return new File(codexRootDir(home), "versions"); }
    static File versionDir(File home, String genId) { return new File(versionsDir(home), genId); }
    static File versionBinaryFile(File home, String genId) { return new File(versionDir(home, genId), "bin/codex"); }
    static File versionManifestFile(File home, String genId) { return new File(versionDir(home, genId), "manifest.json"); }
    static File versionReceiptFile(File home, String genId) { return new File(versionDir(home, genId), "receipt.json"); }
    static File versionNoticesDir(File home, String genId) { return new File(versionDir(home, genId), "notices"); }
    static File stagingDir(File home) { return new File(codexRootDir(home), "staging"); }
    static File stateDir(File home) { return new File(codexRootDir(home), "state"); }
    static File installTxFile(File home) { return new File(stateDir(home), "install-tx.json"); }
    static File lastHealthyFile(File home) { return new File(stateDir(home), "last-healthy.json"); }
    static File installLockFile(File home) { return new File(stateDir(home), "install.lock"); }
    static File verifyEvidenceFile(File home) { return new File(stateDir(home), "verify-evidence.json"); }
    static File leasesDir(File home) { return new File(stateDir(home), "leases"); }
    static File uninstallIntentFile(File home) { return new File(stateDir(home), "uninstall-intent.json"); }
    static File legacyBinaryFile(File home) { return new File(codexRootDir(home), "bin/codex"); }
    static File legacyStateFile(File home) { return new File(codexRootDir(home), "codex-install.json"); }

    static boolean isValidGenerationId(String raw) {
        if (raw == null || raw.length() != GENERATION_ID_LEN) return false;
        for (int i = 0; i < GENERATION_ID_LEN; i++) {
            char c = raw.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    static String computeGenerationId(Map<String, Object> manifest, String sha256Bin) {
        TreeMap<String, Object> seed = new TreeMap<>();
        String codexVer = CodexGenerationIo.firstStr(manifest, "codexVersion", "codex_version");
        String ver = CodexGenerationIo.firstStr(manifest, "version");
        if (ver.isEmpty() && !codexVer.isEmpty()) {
            int sp = codexVer.lastIndexOf(' ');
            ver = sp >= 0 ? codexVer.substring(sp + 1).trim() : codexVer;
        }
        String tag = CodexGenerationIo.firstStr(manifest, "tag");
        if (tag.isEmpty()) tag = ver;
        String abi = CodexGenerationIo.firstStr(manifest, "abi");
        if (abi.isEmpty()) abi = "arm64-v8a";
        String expBin = CodexFirstRunHelper.normalizeSha256(CodexGenerationIo.firstStr(manifest, "sha256Bin", "sha256_bin", "binSha256", "raw_sha256"));
        if (expBin.isEmpty()) expBin = CodexFirstRunHelper.normalizeSha256(sha256Bin);
        seed.put("abi", abi);
        seed.put("asset", CodexGenerationIo.firstStr(manifest, "asset", "assetName", "file", "zst_filename"));
        seed.put("builtAt", CodexGenerationIo.firstStr(manifest, "builtAt", "built_at"));
        seed.put("codexVersion", codexVer);
        seed.put("compat", MiniJson.numLong(manifest, "compat", 1L));
        seed.put("pageSize", CodexGenerationIo.firstPosLong(manifest, 16384L, "page_size_align", "pageSize"));
        seed.put("rawFilename", CodexGenerationIo.firstStr(manifest, "rawFilename", "raw_filename"));
        seed.put("sha256Bin", expBin);
        seed.put("sha256Zst", CodexFirstRunHelper.normalizeSha256(CodexGenerationIo.firstStr(manifest, "sha256Zst", "sha256_zst", "zstSha256", "zst_sha256")));
        seed.put("sizeBin", CodexGenerationIo.firstPosLong(manifest, 0L, "sizeBin", "raw_size"));
        seed.put("sizeZst", CodexGenerationIo.firstPosLong(manifest, 0L, "sizeZst", "zst_size", "size"));
        seed.put("tag", tag);
        return CodexGenerationIo.sha256Hex(CodexFirstRunHelper.canonicalManifestPayload(seed));
    }

    private static PointerInfo inspectPointer(File home) {
        if (home == null) return new PointerInfo(PointerState.MISSING, "");
        File ptr = currentPathFile(home);
        Path p = ptr.toPath();
        if (Files.isSymbolicLink(p)) return new PointerInfo(PointerState.CORRUPT, "");
        if (!ptr.exists()) return new PointerInfo(PointerState.MISSING, "");
        if (!ptr.isFile() || ptr.length() <= 0L || ptr.length() > MAX_POINTER_BYTES) {
            return new PointerInfo(PointerState.CORRUPT, "");
        }
        try {
            String raw = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
            if (raw.endsWith("\r\n")) raw = raw.substring(0, raw.length() - 2);
            else if (raw.endsWith("\n")) raw = raw.substring(0, raw.length() - 1);
            if (raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0 || raw.indexOf('/') >= 0 || raw.indexOf('\\') >= 0) {
                return new PointerInfo(PointerState.CORRUPT, "");
            }
            if (!isValidGenerationId(raw)) return new PointerInfo(PointerState.CORRUPT, "");
            return new PointerInfo(PointerState.VALID, raw);
        } catch (IOException e) {
            return new PointerInfo(PointerState.CORRUPT, "");
        }
    }

    static String readCurrentGenerationId(File home) {
        PointerInfo pi = inspectPointer(home);
        return pi.state() == PointerState.VALID ? pi.generationId() : null;
    }

    static void writeCurrentPointerAtomic(File home, String genId) throws IOException {
        if (!isValidGenerationId(genId)) throw new IOException("invalid generationId");
        File root = codexRootDir(home);
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("mkdir .codnexture failed");
        File ptr = currentPathFile(home);
        File tmp = new File(root, ".current.path.tmp-j" + Thread.currentThread().getId() + "-" + System.nanoTime());
        try {
            CodexGenerationIo.writeBytesSynced(tmp, (genId + "\n").getBytes(StandardCharsets.UTF_8));
            CodexGenerationIo.moveAtomic(tmp.toPath(), ptr.toPath());
            CodexGenerationIo.fsyncDirBestEffort(root.toPath());
            if (!genId.equals(readCurrentGenerationId(home))) {
                throw new IOException("current.path read-back verification failed");
            }
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    static ResolvedGeneration resolveGeneration(File home) {
        if (home == null) {
            return new ResolvedGeneration(false, "", null, null, null, null, null, "none", false, false);
        }
        PointerInfo pi = inspectPointer(home);
        if (pi.state() == PointerState.CORRUPT) {
            return new ResolvedGeneration(false, "", null, null, null, null, null, "none", false, true);
        }
        if (pi.state() == PointerState.VALID) {
            String g = pi.generationId();
            File bin = versionBinaryFile(home, g);
            File rc = versionReceiptFile(home, g);
            Map<String, Object> receipt = CodexGenerationIo.readJsonObject(rc);
            boolean ok = bin.isFile() && !Files.isSymbolicLink(bin.toPath());
            return new ResolvedGeneration(ok, g, bin, versionManifestFile(home, g), rc, versionNoticesDir(home, g), receipt, "generation", false, false);
        }
        File legBin = legacyBinaryFile(home);
        File legState = legacyStateFile(home);
        Map<String, Object> receipt = CodexGenerationIo.readJsonObject(legState);
        boolean found = legBin.isFile() && !Files.isSymbolicLink(legBin.toPath());
        String src = (found || receipt != null) ? "legacy" : "none";
        String gid = (found || receipt != null) ? "legacy" : "";
        return new ResolvedGeneration(found, gid, legBin, null, legState, null, receipt, src, true, false);
    }

    static CommitResult stageAndCommitGeneration(
        File home, String operationId, byte[] binaryBytes, byte[] manifestBytes,
        byte[] pubKey32, Map<String, String> notices, HealthCheck healthCheck, boolean dataFormatCompatible
    ) throws IOException {
        String opId = (operationId == null || operationId.isBlank()) ? ("op-" + UUID.randomUUID()) : operationId.trim();
        if (home == null || binaryBytes == null || binaryBytes.length < 64 || manifestBytes == null) {
            return new CommitResult(false, false, opId, "", "failed", "invalid_args", "missing install payload", "");
        }
        try (CodexInstallCoordinator.LockLease lock = CodexInstallCoordinator.acquireFileLock(home, opId, "install")) {
            if (lock == null) {
                return new CommitResult(false, false, opId, "", "busy", "ERR_INSTALL_LOCK_BUSY", "install lock held by another operation", "");
            }
            return stageAndCommitGenerationLocked(home, opId, binaryBytes, manifestBytes, pubKey32, notices, healthCheck, dataFormatCompatible);
        }
    }

    private static CommitResult stageAndCommitGenerationLocked(
        File home, String opId, byte[] binaryBytes, byte[] manifestBytes,
        byte[] pubKey32, Map<String, String> notices, HealthCheck healthCheck, boolean dataFormatCompatible
    ) throws IOException {
        CodexFirstRunHelper.RemoteManifest rm;
        Map<String, Object> manifestMap;
        try {
            rm = CodexFirstRunHelper.parseManifest(manifestBytes, pubKey32);
            manifestMap = MiniJson.asObj(MiniJson.parse(new String(manifestBytes, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return new CommitResult(false, false, opId, "", "failed", "invalid_manifest", e.getMessage(), "");
        }
        String actualSha = CodexGenerationIo.sha256Hex(binaryBytes);
        String expectedSha = CodexFirstRunHelper.normalizeSha256(rm.sha256Bin());
        if (expectedSha.isEmpty() || !expectedSha.equals(actualSha)) {
            return new CommitResult(false, false, opId, "", "failed", "sha256_mismatch", "binary sha256 mismatch", "");
        }
        long declaredSize = MiniJson.numLong(manifestMap, "sizeBin", 0L);
        if (declaredSize > 0L && declaredSize != binaryBytes.length) {
            return new CommitResult(false, false, opId, "", "failed", "size_mismatch", "binary size mismatch", "");
        }
        File opStage = new File(stagingDir(home), opId);
        File stagedGen = new File(opStage, "gen");
        File stagedBin = new File(stagedGen, "bin/codex");
        try {
            stagedBin.getParentFile().mkdirs();
            CodexGenerationIo.writeBytesSynced(stagedBin, binaryBytes);
            stagedBin.setExecutable(true, false);
            if (!CodexFirstRunHelper.isElf64Aarch64File(stagedBin)) {
                return new CommitResult(false, false, opId, "", "failed", "invalid_elf_header", "not AArch64 ELF64", "");
            }
            if (!CodexVersionProbe.isElf16kAligned(stagedBin)) {
                return new CommitResult(false, false, opId, "", "failed", "elf_not_16k_aligned", "ELF PT_LOAD not 16KB aligned", "");
            }
            String genId = computeGenerationId(manifestMap, expectedSha);
            String oldId = readCurrentGenerationId(home);
            if (genId.equals(oldId) && verifyInstallation(home, "full", true).ok()) {
                return new CommitResult(true, true, opId, genId, "committed", "", "already installed", "");
            }
            CodexGenerationIo.writeTxState(home, opId, oldId == null ? "" : oldId, genId, "staging", expectedSha, "");
            CodexGenerationIo.writeBytesSynced(new File(stagedGen, "manifest.json"), manifestBytes);
            Map<String, String> noticeDigests = CodexGenerationIo.writeGenerationNotices(
                new File(stagedGen, "notices"), notices, genId, manifestMap, rm);
            String receiptJson = CodexGenerationIo.buildReceiptJson(
                genId, opId, rm, manifestMap, expectedSha, binaryBytes.length, noticeDigests);
            CodexGenerationIo.writeBytesSynced(new File(stagedGen, "receipt.json"), receiptJson.getBytes(StandardCharsets.UTF_8));
            File targetGenDir = versionDir(home, genId);
            versionsDir(home).mkdirs();
            if (targetGenDir.exists()) {
                File targetBin = versionBinaryFile(home, genId);
                if (!targetBin.isFile() || !expectedSha.equals(CodexGenerationIo.sha256File(targetBin))) {
                    if (CodexGenerationIo.listActiveLeasedGenerations(home).contains(genId)) {
                        return new CommitResult(false, false, opId, genId, "leased", "ERR_GENERATION_LEASED", "active lease protects generation", "");
                    }
                    CodexGenerationIo.deleteTree(targetGenDir);
                    CodexGenerationIo.moveDir(stagedGen.toPath(), targetGenDir.toPath());
                } else {
                    Map<String, String> repDigests = CodexGenerationIo.writeGenerationNotices(
                        versionNoticesDir(home, genId), notices, genId, manifestMap, rm);
                    String repReceipt = CodexGenerationIo.buildReceiptJson(
                        genId, opId, rm, manifestMap, expectedSha, binaryBytes.length, repDigests);
                    CodexGenerationIo.writeAtomicFile(versionManifestFile(home, genId), manifestBytes);
                    CodexGenerationIo.writeAtomicFile(versionReceiptFile(home, genId), repReceipt.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                CodexGenerationIo.moveDir(stagedGen.toPath(), targetGenDir.toPath());
            }
            CodexGenerationIo.fsyncDirBestEffort(versionsDir(home).toPath());
            File finalBin = versionBinaryFile(home, genId);
            if (!finalBin.isFile() || !expectedSha.equals(CodexGenerationIo.sha256File(finalBin))) {
                throw new IOException("generation read-back verification failed");
            }
            CodexGenerationIo.writeTxState(home, opId, oldId == null ? "" : oldId, genId, "committing", expectedSha, "");
            writeCurrentPointerAtomic(home, genId);
            VERIFY_CACHE.remove(home.getAbsolutePath());
            if (healthCheck != null && !healthCheck.check(finalBin)) {
                return handleFailedHealthCheck(home, opId, oldId, genId, expectedSha, dataFormatCompatible);
            }
            CodexGenerationIo.updateLastHealthy(home, genId, oldId);
            CodexGenerationIo.clearVerifyEvidence(home);
            CodexGenerationIo.writeTxState(home, opId, oldId == null ? "" : oldId, genId, "committed", expectedSha, "");
            CodexGenerationIo.gcUnretainedGenerations(home);
            return new CommitResult(true, false, opId, genId, "committed", "", "committed", "");
        } finally {
            CodexGenerationIo.deleteTree(opStage);
        }
    }

    private static CommitResult handleFailedHealthCheck(
        File home, String opId, String oldId, String genId, String expectedSha, boolean dataFormatCompatible
    ) throws IOException {
        if (!dataFormatCompatible) {
            CodexGenerationIo.writeTxState(home, opId, oldId == null ? "" : oldId, genId, "rollback_blocked", expectedSha, "rollback_incompatible");
            return new CommitResult(false, false, opId, genId, "rollback_blocked", "rollback_incompatible", "incompatible data format prevents auto-rollback", "");
        }
        if (oldId != null && isValidGenerationId(oldId) && versionBinaryFile(home, oldId).isFile()) {
            writeCurrentPointerAtomic(home, oldId);
            VERIFY_CACHE.remove(home.getAbsolutePath());
            CodexGenerationIo.writeTxState(home, opId, oldId, genId, "rolled_back", expectedSha, "health_check_failed");
            return new CommitResult(false, false, opId, genId, "rolled_back", "health_check_failed", "rolled back to previous healthy generation", oldId);
        }
        CodexGenerationIo.writeTxState(home, opId, oldId == null ? "" : oldId, genId, "failed", expectedSha, "health_check_failed");
        return new CommitResult(false, false, opId, genId, "failed", "health_check_failed", "health check failed", "");
    }

    static VerificationResult verifyInstallation(File home, String level) {
        return verifyInstallation(home, level, false, true);
    }

    static VerificationResult verifyInstallation(File home, String level, boolean recheck) {
        return verifyInstallation(home, level, recheck, true);
    }

    static VerificationResult verifyInstallation(File home, String level, boolean recheck, boolean loaderMode) {
        long checkedAt = System.currentTimeMillis();
        String effLevel = "quick".equals(level) ? "quick" : "full";
        if (home == null) {
            return new VerificationResult(false, "", "", "", effLevel, "missing", "missing_binary", checkedAt, VERIFIER_REV, false, "");
        }
        String cacheKey = home.getAbsolutePath();
        PointerInfo pi = inspectPointer(home);
        if (pi.state() == PointerState.CORRUPT) {
            VERIFY_CACHE.remove(cacheKey);
            if ("full".equals(effLevel)) CodexGenerationIo.writeVerifyEvidence(home, "", "", "", "corrupt_current_pointer", checkedAt);
            return new VerificationResult(false, "", "", "", effLevel, "damaged", "corrupt_current_pointer", checkedAt, VERIFIER_REV, "full".equals(effLevel), "corrupt_current_pointer");
        }
        ResolvedGeneration rg = resolveGeneration(home);
        if (rg.binaryPath() == null || (!rg.binaryPath().exists() && !Files.isSymbolicLink(rg.binaryPath().toPath()))) {
            VERIFY_CACHE.remove(cacheKey);
            return new VerificationResult(false, rg.generationId(), "", "", effLevel, "missing", "missing_binary", checkedAt, VERIFIER_REV, false, "");
        }
        String expected = CodexGenerationIo.extractReceiptSha256(rg.receipt());
        Map<String, Object> prevEv = CodexGenerationIo.readJsonObject(verifyEvidenceFile(home));
        boolean prevFail = CodexGenerationIo.isMatchingFailureEvidence(prevEv, rg.generationId(), expected);
        String prevReason = prevFail ? MiniJson.str(prevEv, "reason", "") : "";
        File bin = rg.binaryPath();
        if (Files.isSymbolicLink(bin.toPath()) || !bin.isFile() || (!loaderMode && !bin.canExecute())) {
            VERIFY_CACHE.remove(cacheKey);
            if ("full".equals(effLevel)) CodexGenerationIo.writeVerifyEvidence(home, rg.generationId(), expected, "", "missing_or_invalid_binary", checkedAt);
            return new VerificationResult(false, rg.generationId(), expected, "", effLevel, "damaged", "missing_or_invalid_binary",
                checkedAt, VERIFIER_REV, "full".equals(effLevel) || prevFail, "full".equals(effLevel) ? "missing_or_invalid_binary" : prevReason);
        }
        long binSize = bin.length();
        long binMtime = bin.lastModified();
        long ptrMtime = currentPathFile(home).exists() ? currentPathFile(home).lastModified() : 0L;
        long rcMtime = (rg.receiptPath() != null && rg.receiptPath().exists()) ? rg.receiptPath().lastModified() : 0L;
        if (!recheck && "full".equals(effLevel)) {
            CacheEntry hit = VERIFY_CACHE.get(cacheKey);
            if (hit != null && hit.generationId().equals(rg.generationId()) && hit.expectedDigest().equals(expected)
                && hit.binSize() == binSize && hit.binMtime() == binMtime
                && hit.ptrMtime() == ptrMtime && hit.receiptMtime() == rcMtime
                && hit.level().equals(effLevel) && hit.verifierRev() == VERIFIER_REV) {
                return hit.result();
            }
        }
        if (!CodexFirstRunHelper.isElf64Aarch64File(bin)) {
            VERIFY_CACHE.remove(cacheKey);
            if ("full".equals(effLevel)) CodexGenerationIo.writeVerifyEvidence(home, rg.generationId(), expected, "", "invalid_elf_header", checkedAt);
            return new VerificationResult(false, rg.generationId(), expected, "", effLevel, "incompatible", "invalid_elf_header",
                checkedAt, VERIFIER_REV, "full".equals(effLevel) || prevFail, "full".equals(effLevel) ? "invalid_elf_header" : prevReason);
        }
        if (!CodexVersionProbe.isElf16kAligned(bin)) {
            VERIFY_CACHE.remove(cacheKey);
            if ("full".equals(effLevel)) CodexGenerationIo.writeVerifyEvidence(home, rg.generationId(), expected, "", "elf_not_16k_aligned", checkedAt);
            return new VerificationResult(false, rg.generationId(), expected, "", effLevel, "incompatible", "elf_not_16k_aligned",
                checkedAt, VERIFIER_REV, "full".equals(effLevel) || prevFail, "full".equals(effLevel) ? "elf_not_16k_aligned" : prevReason);
        }
        if (expected.isEmpty()) {
            VERIFY_CACHE.remove(cacheKey);
            if ("full".equals(effLevel)) CodexGenerationIo.writeVerifyEvidence(home, rg.generationId(), "", "", "missing_install_seal", checkedAt);
            return new VerificationResult(false, rg.generationId(), "", "", effLevel, "damaged", "missing_install_seal",
                checkedAt, VERIFIER_REV, "full".equals(effLevel) || prevFail, "full".equals(effLevel) ? "missing_install_seal" : prevReason);
        }
        // 快检仅证明结构可见，绝不清除 full 失败证据！
        if ("quick".equals(effLevel)) {
            return new VerificationResult(true, rg.generationId(), expected, "", "quick", "ok", "", checkedAt, VERIFIER_REV, prevFail, prevReason);
        }
        String actual;
        try {
            actual = CodexGenerationIo.sha256File(bin);
        } catch (IOException e) {
            VERIFY_CACHE.remove(cacheKey);
            return new VerificationResult(false, rg.generationId(), expected, "", "full", "damaged", "missing_or_invalid_binary", checkedAt, VERIFIER_REV, prevFail, prevReason);
        }
        if (bin.length() != binSize || bin.lastModified() != binMtime) {
            VERIFY_CACHE.remove(cacheKey);
            return new VerificationResult(false, rg.generationId(), expected, "", "full", "damaged", "concurrent_modification", checkedAt, VERIFIER_REV, prevFail, prevReason);
        }
        if (!CodexGenerationIo.constantTimeEquals(actual, expected)) {
            VERIFY_CACHE.remove(cacheKey);
            CodexGenerationIo.writeVerifyEvidence(home, rg.generationId(), expected, actual, "sha256_mismatch", checkedAt);
            return new VerificationResult(false, rg.generationId(), expected, actual, "full", "damaged", "sha256_mismatch", checkedAt, VERIFIER_REV, true, "sha256_mismatch");
        }
        if ("generation".equals(rg.source())) {
            String metaReason = CodexGenerationIo.verifyGenerationMeta(rg, expected);
            if (!metaReason.isEmpty()) {
                VERIFY_CACHE.remove(cacheKey);
                CodexGenerationIo.writeVerifyEvidence(home, rg.generationId(), expected, actual, metaReason, checkedAt);
                return new VerificationResult(false, rg.generationId(), expected, actual, "full", "damaged", metaReason, checkedAt, VERIFIER_REV, true, metaReason);
            }
        }
        CodexGenerationIo.clearVerifyEvidence(home);
        VerificationResult okRes = new VerificationResult(true, rg.generationId(), expected, actual, "full", "ok", "", checkedAt, VERIFIER_REV, false, "");
        VERIFY_CACHE.put(cacheKey, new CacheEntry(rg.generationId(), expected, binSize, binMtime, ptrMtime, rcMtime, "full", VERIFIER_REV, okRes));
        return okRes;
    }

    static GenerationLease acquireLease(File home, String generationId, long ownerPid) throws IOException {
        return CodexGenerationIo.acquireLease(home, generationId, ownerPid);
    }

    static void releaseLease(GenerationLease lease) {
        CodexGenerationIo.releaseLease(lease);
    }

    static Set<String> listActiveLeasedGenerations(File home) {
        return CodexGenerationIo.listActiveLeasedGenerations(home);
    }

    static int gcUnretainedGenerations(File home) throws IOException {
        if (home == null) return 0;
        try (CodexInstallCoordinator.LockLease lock = CodexInstallCoordinator.acquireFileLock(home, "gc-" + System.currentTimeMillis(), "gc")) {
            if (lock == null) return 0;
            return CodexGenerationIo.gcUnretainedGenerations(home);
        }
    }

    static RecoveryResult recoverTransaction(File home, File filesDir) throws IOException {
        if (home == null) return new RecoveryResult(false, "", "none", false, false, "home missing");
        try (CodexInstallCoordinator.LockLease lock = CodexInstallCoordinator.acquireFileLock(home, "recover-" + System.currentTimeMillis(), "recover")) {
            if (lock == null) return new RecoveryResult(false, "", "busy", true, false, "install lock held by another operation");
            if (uninstallIntentFile(home).isFile()) {
                uninstallManagedGenerationsLocked(home, filesDir);
                return new RecoveryResult(true, "", "uninstalled", false, true, "completed pending uninstall");
            }
            CodexGenerationIo.cleanOrphanStaging(home);
            String cur = readCurrentGenerationId(home);
            Map<String, Object> tx = CodexGenerationIo.readJsonObject(installTxFile(home));
            String txPhase = tx != null ? MiniJson.str(tx, "phase", "") : "";
            String txNext = tx != null ? MiniJson.str(tx, "nextId", "") : "";
            String txErr = tx != null ? MiniJson.str(tx, "lastError", "") : "";
            if ("rollback_blocked".equals(txPhase) || "rollback_incompatible".equals(txErr)) {
                return new RecoveryResult(false, cur == null ? "" : cur, "rollback_blocked", true, false, "rollback blocked; explicit repair required");
            }
            VerificationResult vr = verifyInstallation(home, "full", true);
            if (vr.ok() && cur != null) {
                String phase = "committed";
                if ("committing".equals(txPhase) && cur.equals(txNext)) {
                    CodexGenerationIo.writeTxState(home, MiniJson.str(tx, "operationId", "recover"), MiniJson.str(tx, "oldId", ""), cur, "committed", vr.expectedDigest(), "");
                    CodexGenerationIo.updateLastHealthy(home, cur, MiniJson.str(tx, "oldId", ""));
                } else if ("staging".equals(txPhase)) {
                    CodexGenerationIo.writeTxState(home, MiniJson.str(tx, "operationId", "recover"), MiniJson.str(tx, "oldId", ""), txNext, "aborted", MiniJson.str(tx, "expectedDigest", ""), "recovered_kept_old");
                    phase = "aborted";
                }
                CodexGenerationIo.gcUnretainedGenerations(home);
                return new RecoveryResult(true, cur, phase, false, false, "active generation healthy");
            }
            return new RecoveryResult(false, cur == null ? "" : cur, "repair_required", true, false,
                "generation verification failed: " + vr.reason());
        }
    }

    static LegacyMigrationResult migrateLegacyLayout(File home, byte[] trustedManifestBytes, byte[] pubKey32) throws IOException {
        if (home == null) return new LegacyMigrationResult(false, "", "missing_home", "home missing");
        if (currentPathFile(home).exists()) {
            String cur = readCurrentGenerationId(home);
            return new LegacyMigrationResult(false, cur == null ? "" : cur, "already_generational", "current.path exists");
        }
        File legBin = legacyBinaryFile(home);
        if (!legBin.isFile() || Files.isSymbolicLink(legBin.toPath())) {
            return new LegacyMigrationResult(false, "", "no_legacy_binary", "no legacy binary");
        }
        if (trustedManifestBytes == null || trustedManifestBytes.length == 0) {
            return new LegacyMigrationResult(false, "", "unverifiable_legacy", "trusted signed manifest required");
        }
        byte[] binBytes = Files.readAllBytes(legBin.toPath());
        CommitResult res = stageAndCommitGeneration(home, "legacy-migrate", binBytes, trustedManifestBytes, pubKey32, Map.of(), null, true);
        if (!res.ok()) {
            return new LegacyMigrationResult(false, "", res.errorCode(), res.message());
        }
        return new LegacyMigrationResult(true, res.generationId(), "", "migrated");
    }

    static void uninstallManagedGenerations(File home, File filesDir) throws IOException {
        if (home == null) return;
        try (CodexInstallCoordinator.LockLease lock = CodexInstallCoordinator.acquireFileLock(home, "uninstall-" + System.currentTimeMillis(), "uninstall")) {
            if (lock == null) throw new IOException("ERR_INSTALL_LOCK_BUSY: install lock held by another operation");
            uninstallManagedGenerationsLocked(home, filesDir);
        }
    }

    private static void uninstallManagedGenerationsLocked(File home, File filesDir) throws IOException {
        VERIFY_CACHE.remove(home.getAbsolutePath());
        CodexGenerationIo.performUninstallFiles(home, filesDir);
    }

    static String readProcStartTime(long pid) { return CodexGenerationIo.readProcStartTime(pid); }
    static boolean isPidAlive(long pid, String expectedStartTime) { return CodexGenerationIo.isPidAlive(pid, expectedStartTime); }
    static String jsonStr(String s) { return CodexGenerationIo.jsonStr(s); }
}
