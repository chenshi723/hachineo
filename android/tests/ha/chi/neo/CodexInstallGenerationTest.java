package ha.chi.neo;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * S1 分代安装事务 + S2.1 统一校验合同（Java 侧）：
 * 覆盖 F01–F06 与 F10 监护边界：
 *   1. current.path 严格单行 64-hex 受限代 ID 校验（拒绝斜杠/.. /绝对路径/多行/软链/越界）；
 *   2. 同代幂等、升代、同 tag 新修订独立成代、ResolvedGeneration 单次解析与全读端一致；
 *   3. CodexInstallCoordinator 跨进程稳定 FileChannel FileLock（>120s 绝不按年龄抢锁）、空间预检差 1 字节拒装保旧；
 *   4. 逐阶段中断恢复、健康探测回滚与不兼容拒回滚、双代损坏保留现场不选最新目录、活跃租约阻止 GC；
 *   5. 旧扁平布局只读盘点：不可证明时拒伪造收据并保留原件，可信签名清单+摘要匹配时导入；
 *   6. 统一校验合同与 Node 坏样本同结论，快检绝不清 full 失败证据；
 *   7. FactoryReset / ShareCodexHelper / Docs 与卸载监护边界。
 */
public final class CodexInstallGenerationTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testPointerValidationAndF01Lifecycle();
        testCoordinatorLockAndSpacePreflightF02F04();
        testCrashRecoveryLeasesAndRollbackF03F06();
        testLegacyMigrationNoForgedReceipt();
        testUnifiedVerificationContractAndQuickFullIsolationF05S21();
        testReaderConsistencyAndCustodyF10();
        testCrossLanguageParityLocksLeasesAndRollbackBlockedB3B4();
        testGate2FreshnessMetaParityAndManifestPolicy();
        testApi26PidAndProcStatCompatibility();
        System.out.println("PASS CodexInstallGenerationTest (" + passed + " assertions)");
    }

    private static void testPointerValidationAndF01Lifecycle() throws Exception {
        Path tmp = Files.createTempDirectory("java-s1-f01-");
        try {
            File home = tmp.toFile();
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);

            // 1. 严格代 ID 格式校验
            String goodId = "a".repeat(64);
            check(CodexGenerationStore.isValidGenerationId(goodId), "64-hex lowercase valid");
            for (String bad : List.of("", "A".repeat(64), "../escape", "/etc/passwd", "a\\b", goodId + "\nsecond", "short")) {
                check(!CodexGenerationStore.isValidGenerationId(bad), "reject invalid genId: " + bad);
            }

            // 2. 首装生成唯一提交点 current.path + 不可变版本目录
            byte[] elf1 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x11);
            String sha1 = sha256Hex(elf1);
            byte[] manifest1 = signManifestJson(kp, buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", sha1, elf1.length));
            CodexGenerationStore.CommitResult c1 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-1", elf1, manifest1, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(c1.ok() && !c1.alreadyInstalled(), "fresh install commits generation");
            check(CodexGenerationStore.isValidGenerationId(c1.generationId()), "genId is valid 64-hex");

            File ptr = CodexGenerationStore.currentPathFile(home);
            check(ptr.isFile() && !Files.isSymbolicLink(ptr.toPath()), "current.path is regular file");
            check(c1.generationId().equals(Files.readString(ptr.toPath(), StandardCharsets.UTF_8).trim()), "current.path contains exact genId");

            // 3. 同代重复提交幂等
            CodexGenerationStore.CommitResult cRepeat = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-2", elf1, manifest1, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(cRepeat.ok() && cRepeat.alreadyInstalled() && c1.generationId().equals(cRepeat.generationId()),
                "repeat same generation is no-op");

            // 4. 同 tag 不同 sha256Bin 新修订 -> 独立成代，不按显示版本去重
            byte[] elf1b = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x22);
            String sha1b = sha256Hex(elf1b);
            byte[] manifest1b = signManifestJson(kp, buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", sha1b, elf1b.length));
            CodexGenerationStore.CommitResult c1b = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-3", elf1b, manifest1b, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(c1b.ok() && !c1b.alreadyInstalled() && !c1.generationId().equals(c1b.generationId()),
                "same tag new sha256Bin produces distinct generationId");

            CodexGenerationStore.ResolvedGeneration resolved = CodexGenerationStore.resolveGeneration(home);
            check(resolved.found() && c1b.generationId().equals(resolved.generationId()), "ResolvedGeneration matches active gen");
            check(resolved.binaryPath().equals(CodexGenerationStore.versionBinaryFile(home, c1b.generationId())),
                "ResolvedGeneration binaryPath under versions/<genId>/bin/codex");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void testCoordinatorLockAndSpacePreflightF02F04() throws Exception {
        Path tmp = Files.createTempDirectory("java-s1-f02-f04-");
        try {
            File home = tmp.toFile();
            // 1. 稳定 FileLock：持有超过 120s（模拟 600s 前获取）绝不按年龄抢锁
            CodexInstallCoordinator.LockLease l1 = CodexInstallCoordinator.acquireFileLock(
                home, "op-hold-long", "target-a", System.currentTimeMillis() - 600_000L);
            check(l1 != null, "acquire initial file lock");
            File lockFile = CodexGenerationStore.installLockFile(home);
            Object fileKeyBefore = Files.readAttributes(lockFile.toPath(), "unix:ino").get("ino");

            // 模拟同进程外另一把活跃锁（直接持着 l1）：另一目标必须明确 busy，绝不抢锁
            CodexInstallCoordinator.LockLease l2 = CodexInstallCoordinator.acquireFileLock(
                home, "op-contend", "target-b", System.currentTimeMillis());
            check(l2 == null, "active lock >120s must NOT be stolen by age");

            // 模拟另一个独立 FileChannel 尝试 tryLock（进程级锁语义验证）
            l1.close();
            check(lockFile.exists(), "install.lock file is stable and not deleted on release");
            Object fileKeyAfter = Files.readAttributes(lockFile.toPath(), "unix:ino").get("ino");
            check(fileKeyBefore.equals(fileKeyAfter), "install.lock inode stays stable");

            // 锁已释放后，另一操作获取新锁，迟到释放旧句柄绝不清除新锁记录
            CodexInstallCoordinator.LockLease lNew = CodexInstallCoordinator.acquireFileLock(
                home, "op-new", "target-c", System.currentTimeMillis());
            check(lNew != null, "new holder acquires lock cleanly");
            l1.close(); // 迟到重复释放旧句柄
            String lockJson = Files.readString(lockFile.toPath(), StandardCharsets.UTF_8);
            check(lockJson.contains("\"op-new\"") && lockJson.contains("\"active\":true"),
                "stale handle close must NOT clear newer lock holder");
            lNew.close();

            // 2. 空间预检差 1 字节 -> 拒绝安装，绝不删旧代
            long required = CodexInstallCoordinator.estimateRequiredBytes(10_000L, 40_000L, 0L);
            check(required > 50_000L, "incremental requirement includes metadata & reserve");
            CodexInstallCoordinator.SpaceCheckResult shortBy1 = CodexInstallCoordinator.checkSpace(required - 1L, 10_000L, 40_000L, 0L);
            check(!shortBy1.ok() && shortBy1.deficitBytes() == 1L, "space preflight short by 1 byte rejected");
            CodexInstallCoordinator.SpaceCheckResult exactOk = CodexInstallCoordinator.checkSpace(required, 10_000L, 40_000L, 0L);
            check(exactOk.ok() && exactOk.deficitBytes() == 0L, "exact space passes preflight");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void testCrashRecoveryLeasesAndRollbackF03F06() throws Exception {
        Path tmp = Files.createTempDirectory("java-s1-f03-f06-");
        try {
            File home = tmp.toFile();
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);

            byte[] elf1 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x31);
            byte[] m1 = signManifestJson(kp, buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", sha256Hex(elf1), elf1.length));
            CodexGenerationStore.CommitResult c1 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-1", elf1, m1, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);

            // 1. 活跃租约阻止 GC 误删 gen1
            CodexGenerationStore.GenerationLease lease1 = CodexGenerationStore.acquireLease(home, c1.generationId(), ProcessHandle.current().pid());
            byte[] elf2 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x32);
            byte[] m2 = signManifestJson(kp, buildManifestJson("rust-v0.179.0", "codex-cli 0.179.0", sha256Hex(elf2), elf2.length));
            CodexGenerationStore.CommitResult c2 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-2", elf2, m2, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);

            byte[] elf3 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x33);
            byte[] m3 = signManifestJson(kp, buildManifestJson("rust-v0.180.0", "codex-cli 0.180.0", sha256Hex(elf3), elf3.length));
            CodexGenerationStore.CommitResult c3 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-3", elf3, m3, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);

            CodexGenerationStore.gcUnretainedGenerations(home);
            check(CodexGenerationStore.versionBinaryFile(home, c1.generationId()).isFile(),
                "active lease protects gen1 from GC");

            // 释放租约后 GC 回收 gen1，保留 gen2（上一健康代）与 gen3（当前代）
            CodexGenerationStore.releaseLease(lease1);
            CodexGenerationStore.gcUnretainedGenerations(home);
            check(!CodexGenerationStore.versionDir(home, c1.generationId()).exists(), "unleased old gen1 GC'd");
            check(CodexGenerationStore.versionBinaryFile(home, c2.generationId()).isFile(), "previous healthy gen2 retained");
            check(CodexGenerationStore.versionBinaryFile(home, c3.generationId()).isFile(), "active gen3 retained");

            // 2. 新代健康探测失败 + 数据兼容 -> 回滚到 c3
            byte[] elf4 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x34);
            byte[] m4 = signManifestJson(kp, buildManifestJson("rust-v0.181.0", "codex-cli 0.181.0", sha256Hex(elf4), elf4.length));
            CodexGenerationStore.CommitResult c4Bad = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-4", elf4, m4, pub, Map.of("LICENSE", "Apache-2.0\n"), bin -> false, true);
            check(!c4Bad.ok() && c3.generationId().equals(c4Bad.rolledBackTo()), "compatible health fail rolls back to c3");
            check(c3.generationId().equals(CodexGenerationStore.readCurrentGenerationId(home)), "current.path restored to c3");

            // 3. 新代健康探测失败 + 数据不兼容 -> 拒绝自动回滚
            CodexGenerationStore.CommitResult c4Incompat = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-5", elf4, m4, pub, Map.of("LICENSE", "Apache-2.0\n"), bin -> false, false);
            check(!c4Incompat.ok() && "rollback_incompatible".equals(c4Incompat.errorCode()),
                "incompatible data refuses auto-rollback");

            // 4. 损坏指针（路径穿越 / 软链）与双代损坏不选最新目录
            File ptr = CodexGenerationStore.currentPathFile(home);
            Files.writeString(ptr.toPath(), "../escape\n", StandardCharsets.UTF_8);
            CodexGenerationStore.VerificationResult vPtr = CodexGenerationStore.verifyInstallation(home, "full");
            check(!vPtr.ok() && "damaged".equals(vPtr.state()) && "corrupt_current_pointer".equals(vPtr.reason()),
                "corrupt pointer rejected cleanly");

            // 恢复指针并破坏 c3 与 c2 二进制 -> 恢复报告 repairRequired 且保留现场原件
            Files.writeString(ptr.toPath(), c3.generationId() + "\n", StandardCharsets.UTF_8);
            Files.write(CodexGenerationStore.versionBinaryFile(home, c3.generationId()).toPath(), new byte[] { 1, 2, 3 });
            Files.write(CodexGenerationStore.versionBinaryFile(home, c2.generationId()).toPath(), new byte[] { 1, 2, 3 });
            CodexGenerationStore.RecoveryResult rec = CodexGenerationStore.recoverTransaction(home, null);
            check(rec.repairRequired(), "both generations corrupt reports repairRequired");
            check(CodexGenerationStore.versionBinaryFile(home, c3.generationId()).isFile(), "corrupt generation files preserved");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void testLegacyMigrationNoForgedReceipt() throws Exception {
        Path tmp = Files.createTempDirectory("java-s1-legacy-");
        try {
            File home = tmp.toFile();
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);

            byte[] elf = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x45);
            String sha = sha256Hex(elf);
            File legacyBin = new File(home, ".codnexture/bin/codex");
            legacyBin.getParentFile().mkdirs();
            Files.write(legacyBin.toPath(), elf);
            Files.writeString(new File(home, ".codnexture/codex-install.json").toPath(),
                "{\"version\":\"rust-v0.178.0\",\"sha256Bin\":\"" + sha + "\"}\n", StandardCharsets.UTF_8);

            // 无可信签名清单 -> 拒绝导入，不伪造 current.path，保留旧文件
            CodexGenerationStore.LegacyMigrationResult noTrust = CodexGenerationStore.migrateLegacyLayout(home, null, pub);
            check(!noTrust.imported() && "unverifiable_legacy".equals(noTrust.reason()),
                "refuses to forge receipt for unverifiable legacy layout");
            check(!CodexGenerationStore.currentPathFile(home).exists() && legacyBin.isFile(),
                "unverifiable legacy keeps legacy binary intact without creating current.path");

            // 提供匹配签名清单 -> 导入成代并提交 current.path
            byte[] signedManifest = signManifestJson(kp, buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", sha, elf.length));
            CodexGenerationStore.LegacyMigrationResult okMig = CodexGenerationStore.migrateLegacyLayout(home, signedManifest, pub);
            check(okMig.imported() && CodexGenerationStore.isValidGenerationId(okMig.generationId()),
                "trusted manifest + matching digest imports legacy into generation");
            check(CodexGenerationStore.verifyInstallation(home, "full").ok(), "imported legacy generation passes full verify");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void testUnifiedVerificationContractAndQuickFullIsolationF05S21() throws Exception {
        Path tmp = Files.createTempDirectory("java-s21-verify-");
        try {
            File home = tmp.toFile();
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);

            // 1. 4KB 对齐 ELF 在提交期即被拒（F05）
            byte[] elf4k = buildElf64(4096, 183, 4096L, 0L, 0L, (byte) 0x51);
            byte[] m4k = signManifestJson(kp, buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", sha256Hex(elf4k), elf4k.length));
            CodexGenerationStore.CommitResult bad4k = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-4k", elf4k, m4k, pub, Map.of(), null, true);
            check(!bad4k.ok() && "elf_not_16k_aligned".equals(bad4k.errorCode()), "4KB ELF rejected fail-closed");

            // 2. 合法 16KB ELF 安装并通过 full 校验
            byte[] elfOk = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x52);
            String shaOk = sha256Hex(elfOk);
            byte[] mOk = signManifestJson(kp, buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", shaOk, elfOk.length));
            CodexGenerationStore.CommitResult committed = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-ok", elfOk, mOk, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(committed.ok(), "valid 16KB ELF commits");

            CodexGenerationStore.VerificationResult fullOk = CodexGenerationStore.verifyInstallation(home, "full");
            check(fullOk.ok() && "ok".equals(fullOk.state()) && "full".equals(fullOk.level())
                && committed.generationId().equals(fullOk.generationId())
                && shaOk.equals(fullOk.expectedDigest()) && fullOk.checkedAt() > 0L,
                "unified verification contract fields populated");

            // 3. 篡改尾部 1 字节 -> full 失败并持久化证据；后续 quick 绝不清除 full 失败证据！
            File bin = CodexGenerationStore.versionBinaryFile(home, committed.generationId());
            byte[] tampered = Arrays.copyOf(elfOk, elfOk.length);
            tampered[tampered.length - 1] ^= (byte) 0xff;
            Files.write(bin.toPath(), tampered);

            CodexGenerationStore.VerificationResult fullBad = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(!fullBad.ok() && "damaged".equals(fullBad.state()) && "sha256_mismatch".equals(fullBad.reason()),
                "tampered binary fails full verification with sha256_mismatch");

            CodexGenerationStore.VerificationResult quickAfterBad = CodexGenerationStore.verifyInstallation(home, "quick");
            check("quick".equals(quickAfterBad.level()) && quickAfterBad.hasFullFailureEvidence(),
                "quick check preserves persisted full failure evidence");
            check(CodexGenerationStore.verifyEvidenceFile(home).isFile(), "verify-evidence.json retained after quick check");

            // 恢复正确字节后 full 校验通过 -> 清除 full 失败证据
            Files.write(bin.toPath(), elfOk);
            CodexGenerationStore.VerificationResult fullRestored = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(fullRestored.ok() && !fullRestored.hasFullFailureEvidence(), "full verify pass clears full failure evidence");

            // 4. 软链与非 AArch64 ELF 与 Node 结论严格一致
            File outside = new File(home, "outside-elf");
            Files.write(outside.toPath(), elfOk);
            bin.delete();
            Files.createSymbolicLink(bin.toPath(), outside.toPath());
            CodexGenerationStore.VerificationResult symRes = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(!symRes.ok() && "damaged".equals(symRes.state()) && "missing_or_invalid_binary".equals(symRes.reason()),
                "symlink binary rejected with identical reason as Node");
            bin.delete();

            byte[] x86Elf = buildElf64(4096, 62, 16384L, 0L, 0L, (byte) 0x53);
            Files.write(bin.toPath(), x86Elf);
            CodexGenerationStore.VerificationResult x86Res = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(!x86Res.ok() && "incompatible".equals(x86Res.state()) && "invalid_elf_header".equals(x86Res.reason()),
                "x86 ELF rejected with identical state/reason as Node");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void testReaderConsistencyAndCustodyF10() throws Exception {
        Path tmp = Files.createTempDirectory("java-s1-custody-");
        try {
            File home = new File(tmp.toFile(), "home");
            File usr = new File(tmp.toFile(), "usr");
            home.mkdirs();
            usr.mkdirs();
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);

            byte[] elf = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x61);
            String sha = sha256Hex(elf);
            byte[] m = signManifestJson(kp, buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", sha, elf.length));
            CodexGenerationStore.CommitResult c = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-r", elf, m, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);

            File expectedBin = CodexGenerationStore.versionBinaryFile(home, c.generationId());
            check(expectedBin.equals(CodexFirstRunHelper.codexBinary(home)), "CodexFirstRunHelper.codexBinary resolves active generation");
            check("0.178.0".equals(CodexFirstRunHelper.installedCodexVersion(home)), "installedCodexVersion reads generation receipt");
            check(sha.equals(CodexFirstRunHelper.installedCodexSha256(home)), "installedCodexSha256 reads generation receipt");
            check(expectedBin.equals(NativeLibEnv.probeCodexBinary(home, usr)), "NativeLibEnv.probeCodexBinary resolves active generation");

            // 监护边界：FactoryReset 不动 current.path / versions / state；Docs 与 ShareCodexHelper 保护受管状态
            List<String> move = List.of(FactoryReset.MOVE);
            List<String> keys = List.of(FactoryReset.KEYS);
            for (String managed : List.of(".codnexture/current.path", ".codnexture/versions", ".codnexture/state", ".codnexture/staging")) {
                check(!move.contains(managed) && !keys.contains(managed), "FactoryReset preserves " + managed);
            }
            check(Docs.sensitive(new File(home, ".codnexture/current.path")), "Docs blocks .codnexture/current.path");
            check(Docs.sensitive(new File(home, ".codnexture/state/install-tx.json")), "Docs blocks .codnexture/state/install-tx.json");
            check(ShareCodexHelper.isCodexSecret(new File(home, ".codnexture/state/install-tx.json")),
                "ShareCodexHelper blocks .codnexture/state/install-tx.json");
            check(ShareCodexHelper.isCodexSecret(new File(home, ".codnexture/versions/" + c.generationId() + "/receipt.json")),
                "ShareCodexHelper blocks generation receipt.json");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void testCrossLanguageParityLocksLeasesAndRollbackBlockedB3B4() throws Exception {
        Path tmp = Files.createTempDirectory("java-s51-b3-b4-");
        try {
            File home = new File(tmp.toFile(), "home");
            File filesDir = new File(tmp.toFile(), "files");
            home.mkdirs();
            filesDir.mkdirs();
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);

            byte[] elf1 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x71);
            String sha1 = sha256Hex(elf1);
            String m1Unsigned = buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", sha1, elf1.length);
            byte[] m1 = signManifestJson(kp, m1Unsigned);
            CodexGenerationStore.CommitResult c1 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-x1", elf1, m1, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(c1.ok(), "commit gen1 for cross-language tests");

            // 1. Java vs Node computeGenerationId 逐字节对齐
            String nodeGenId = runNodeInline(home,
                "import { computeGenerationId } from './gateway/gw/install-codex-gen.mjs';"
                + "const m = JSON.parse(process.argv[1]);"
                + "process.stdout.write(computeGenerationId(m));",
                new String(m1, StandardCharsets.UTF_8)
            ).trim();
            check(c1.generationId().equals(nodeGenId),
                "Java & Node computeGenerationId identical: java=" + c1.generationId() + " node=" + nodeGenId);

            // 2. B3: Node 持有 >120s 写锁期间，Java 卸载/恢复/安装必须拒绝且不删 current.path 与二进制
            long myPid = ProcessHandle.current().pid();
            String nodeHoldScript =
                "import { acquireCodexInstallLock } from './gateway/gw/install-codex-gen.mjs';"
                + "const l = acquireCodexInstallLock({ home: process.argv[1], operationId: 'node-hold', acquiredAt: Date.now() - 240000 });"
                + "console.log('LOCKED:' + l.token);"
                + "setTimeout(() => { l.release(); process.exit(0); }, 15000);";
            Process nodeHolder = startNodeProcess(home, nodeHoldScript, home.getAbsolutePath());
            try {
                String line = readFirstLine(nodeHolder);
                check(line != null && line.startsWith("LOCKED:"), "Node child acquired install lock");
                boolean uninstallRejected = false;
                try {
                    CodexGenerationStore.uninstallManagedGenerations(home, filesDir);
                } catch (java.io.IOException busy) {
                    uninstallRejected = busy.getMessage() != null && busy.getMessage().contains("ERR_INSTALL_LOCK_BUSY");
                }
                check(uninstallRejected, "Java uninstall must reject while Node holds >120s lock");
                check(CodexGenerationStore.currentPathFile(home).isFile(), "current.path preserved when lock busy");
                check(CodexGenerationStore.versionBinaryFile(home, c1.generationId()).isFile(), "gen1 binary preserved when lock busy");

                CodexGenerationStore.CommitResult commitBusy = CodexGenerationStore.stageAndCommitGeneration(
                    home, "op-busy", elf1, m1, pub, Map.of(), null, true);
                check(!commitBusy.ok() && "ERR_INSTALL_LOCK_BUSY".equals(commitBusy.errorCode()),
                    "Java stageAndCommitGeneration returns ERR_INSTALL_LOCK_BUSY under Node lock");
            } finally {
                nodeHolder.destroyForcibly();
                nodeHolder.waitFor();
            }

            // 3. B3 反向: Java 持有 >120s 锁期间，Node CLI 卸载必须失败且不删文件
            try (CodexInstallCoordinator.LockLease jLock = CodexInstallCoordinator.acquireFileLock(
                    home, "java-hold-long", "install", System.currentTimeMillis() - 240_000L)) {
                check(jLock != null, "Java acquires lock");
                ProcessResult nodeUninst = execNodeScript("android/assets/scripts/install-codex.mjs", home, "--uninstall");
                check(nodeUninst.code != 0, "Node CLI uninstall must fail while Java holds >120s lock");
                check(CodexGenerationStore.currentPathFile(home).isFile(), "current.path intact under Java lock");
            }

            // 4. B4: Java .lease.json 保护 Node GC，Node .lease.json 与旧 *.json 保护 Java GC
            CodexGenerationStore.GenerationLease jLease1 = CodexGenerationStore.acquireLease(home, c1.generationId(), myPid);
            check(jLease1.leaseFile().getName().endsWith(".lease.json"), "Java writes unified .lease.json");
            String jLeaseJson = Files.readString(jLease1.leaseFile().toPath(), StandardCharsets.UTF_8);
            check(jLeaseJson.contains("\"ownerStartTime\""), "Java lease uses canonical ownerStartTime");

            byte[] elf2 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x72);
            byte[] m2 = signManifestJson(kp, buildManifestJson("rust-v0.179.0", "codex-cli 0.179.0", sha256Hex(elf2), elf2.length));
            CodexGenerationStore.CommitResult c2 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-x2", elf2, m2, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            byte[] elf3 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x73);
            byte[] m3 = signManifestJson(kp, buildManifestJson("rust-v0.180.0", "codex-cli 0.180.0", sha256Hex(elf3), elf3.length));
            CodexGenerationStore.CommitResult c3 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-x3", elf3, m3, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(c2.ok() && c3.ok(), "commit gen2 and gen3");
            check(CodexGenerationStore.versionBinaryFile(home, c1.generationId()).isFile(), "Java GC during upgrade protects Java leased gen1");

            String nodeGcOut = runNodeInline(home,
                "import { listActiveLeases, gcCodexGenerations } from './gateway/gw/install-codex.mjs';"
                + "const h = process.argv[1];"
                + "const leases = listActiveLeases({ home: h });"
                + "const removed = gcCodexGenerations({ home: h });"
                + "process.stdout.write(JSON.stringify({ hasJavaLease: leases.some((l) => l.generationId === process.argv[2]), removed }));",
                home.getAbsolutePath(), c1.generationId()
            );
            check(nodeGcOut.contains("\"hasJavaLease\":true"), "Node detects Java .lease.json");
            check(CodexGenerationStore.versionBinaryFile(home, c1.generationId()).isFile(), "Node GC protects Java leased gen1");
            CodexGenerationStore.releaseLease(jLease1);

            // Node 写 .lease.json -> Java GC 必须保护
            String nodeLeasePath = runNodeInline(home,
                "import { acquireGenerationLease } from './gateway/gw/install-codex-gen.mjs';"
                + "const l = acquireGenerationLease({ home: process.argv[1], generationId: process.argv[2], ownerPid: Number(process.argv[3]) });"
                + "process.stdout.write(l.leasePath);",
                home.getAbsolutePath(), c1.generationId(), String.valueOf(myPid)
            ).trim();
            check(new File(nodeLeasePath).isFile(), "Node created lease file");
            CodexGenerationStore.gcUnretainedGenerations(home);
            check(CodexGenerationStore.versionBinaryFile(home, c1.generationId()).isFile(), "Java GC protects Node .lease.json gen1");
            new File(nodeLeasePath).delete();

            // 5. P1-1: rollback_blocked 保持不可自动解锁
            byte[] elf4 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x74);
            byte[] m4 = signManifestJson(kp, buildManifestJson("rust-v0.181.0", "codex-cli 0.181.0", sha256Hex(elf4), elf4.length));
            CodexGenerationStore.CommitResult c4 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-x4", elf4, m4, pub, Map.of("LICENSE", "Apache-2.0\n"), bin -> false, false);
            check(!c4.ok() && "rollback_blocked".equals(c4.phase()), "incompatible health fail enters rollback_blocked");
            CodexGenerationStore.RecoveryResult recBlocked = CodexGenerationStore.recoverTransaction(home, filesDir);
            check(!recBlocked.ok() && "rollback_blocked".equals(recBlocked.recoveredPhase()) && recBlocked.repairRequired(),
                "recoverTransaction preserves rollback_blocked without auto-commit");

            // 6. B3 意图落盘失败阻断卸载：将 uninstall-intent.json 占成目录，卸载必须抛 IOException 且指针/版本完好
            File intentDir = CodexGenerationStore.uninstallIntentFile(home);
            intentDir.mkdirs();
            boolean intentBlocked = false;
            try {
                CodexGenerationStore.uninstallManagedGenerations(home, filesDir);
            } catch (java.io.IOException expected) {
                intentBlocked = true;
            }
            check(intentBlocked, "uninstall aborts cleanly when uninstall-intent.json write fails");
            check(CodexGenerationStore.currentPathFile(home).isFile(), "current.path intact when intent write fails");
            check(CodexGenerationStore.versionBinaryFile(home, c3.generationId()).isFile(), "versions intact when intent write fails");
            intentDir.delete();
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void testGate2FreshnessMetaParityAndManifestPolicy() throws Exception {
        Path tmp = Files.createTempDirectory("java-gate2-repairs-");
        try {
            File home = new File(tmp.toFile(), "home");
            File filesDir = new File(tmp.toFile(), "files");
            home.mkdirs();
            filesDir.mkdirs();
            KeyPair kp = generateEd25519KeyPair();
            byte[] pub = rawEd25519PublicKey(kp);

            // 1. Metadata seal & same-generation repair (tag alignment, MODIFICATIONS.txt, noticeDigests)
            byte[] elf1 = buildElf64(4096, 183, 16384L, 0L, 0L, (byte) 0x81);
            String sha1 = sha256Hex(elf1);
            byte[] m1 = signManifestJson(kp, buildManifestJson("rust-v0.178.0", "codex-cli 0.178.0", sha1, elf1.length));
            CodexGenerationStore.CommitResult c1 = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-g2-1", elf1, m1, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(c1.ok(), "commit gen for gate2 checks");
            File modFile = new File(CodexGenerationStore.versionNoticesDir(home, c1.generationId()), "MODIFICATIONS.txt");
            check(modFile.isFile() && modFile.length() > 0L, "stageAndCommitGeneration writes MODIFICATIONS.txt");

            // 1a. Tampering MODIFICATIONS.txt triggers notices_digest_mismatch
            Files.writeString(modFile.toPath(), "tampered-mod\n", StandardCharsets.UTF_8);
            CodexGenerationStore.VerificationResult vModTamper = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(!vModTamper.ok() && "notices_digest_mismatch".equals(vModTamper.reason()),
                "tampered MODIFICATIONS.txt fails with notices_digest_mismatch: " + vModTamper.reason());

            // 1b. Deleting MODIFICATIONS.txt triggers missing_or_invalid_notices
            modFile.delete();
            CodexGenerationStore.VerificationResult vModMissing = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(!vModMissing.ok() && "missing_or_invalid_notices".equals(vModMissing.reason()),
                "missing MODIFICATIONS.txt fails with missing_or_invalid_notices: " + vModMissing.reason());

            // 1c. Same-generation repair restores MODIFICATIONS.txt + noticeDigests
            CodexGenerationStore.CommitResult cRep = CodexGenerationStore.stageAndCommitGeneration(
                home, "op-g2-rep", elf1, m1, pub, Map.of("LICENSE", "Apache-2.0\n"), null, true);
            check(cRep.ok(), "same-gen repair succeeds");
            CodexGenerationStore.VerificationResult vAfterRep = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(vAfterRep.ok() && modFile.isFile(), "same-gen repair restores MODIFICATIONS.txt and full verification");

            // 1d. Receipt vs manifest tag mismatch triggers manifest_digest_mismatch
            File manFile = CodexGenerationStore.versionManifestFile(home, c1.generationId());
            String manOrig = Files.readString(manFile.toPath(), StandardCharsets.UTF_8);
            Files.writeString(manFile.toPath(), manOrig.replace("\"rust-v0.178.0\"", "\"rust-v0.999.0\""), StandardCharsets.UTF_8);
            CodexGenerationStore.VerificationResult vTagMismatch = CodexGenerationStore.verifyInstallation(home, "full", true);
            check(!vTagMismatch.ok() && "manifest_digest_mismatch".equals(vTagMismatch.reason()),
                "receipt vs manifest tag mismatch fails: " + vTagMismatch.reason());
            Files.writeString(manFile.toPath(), manOrig, StandardCharsets.UTF_8);
            check(CodexGenerationStore.verifyInstallation(home, "full", true).ok(), "restored manifest passes full verify");

            // 2. Real CodexFirstRunHelper.checkCodexUpdate: same-version rebuild + tampered payload (localUsable=false)
            Updater.Item upItem = new Updater.Item("claude", "Codex CLI");
            CodexFirstRunHelper.RemoteManifest sameRemote = new CodexFirstRunHelper.RemoteManifest(
                "0.178.0", sha1, "2026-12-20T00:00:00Z", "rust-v0.178.0");
            CodexFirstRunHelper.checkCodexUpdate(home, filesDir, true, upItem, sameRemote);
            check(upItem.freshness != null && upItem.freshness.localUsable()
                && !upItem.freshness.sameVersionRebuild()
                && UpdateFreshness.STATUS_VERIFIED.equals(upItem.freshness.remoteStatus())
                && sha1.equals(upItem.freshness.installedDigest())
                && sha1.equals(upItem.freshness.latestDigest())
                && "rust-v0.178.0".equals(upItem.freshness.installedTag())
                && "rust-v0.178.0".equals(upItem.freshness.latestTag()),
                "checkCodexUpdate populates 8-arg freshness fields on up-to-date match");

            String rebuildSha = "e".repeat(64);
            Updater.Item rebuildItem = new Updater.Item("claude", "Codex CLI");
            CodexFirstRunHelper.RemoteManifest rebuildRemote = new CodexFirstRunHelper.RemoteManifest(
                "0.178.0", rebuildSha, "2026-12-20T06:00:00Z", "rust-v0.178.0");
            CodexFirstRunHelper.checkCodexUpdate(home, filesDir, true, rebuildItem, rebuildRemote);
            check(rebuildItem.freshness != null && rebuildItem.freshness.localUsable()
                && rebuildItem.freshness.sameVersionRebuild()
                && UpdateFreshness.STATUS_UPDATE_AVAILABLE.equals(rebuildItem.freshness.remoteStatus())
                && sha1.equals(rebuildItem.freshness.installedDigest())
                && rebuildSha.equals(rebuildItem.freshness.latestDigest()),
                "checkCodexUpdate detects sameVersionRebuild and populates digests");

            // Tamper payload bytes after valid 16KB ELF header (header+align stay intact!)
            File binFile = CodexGenerationStore.versionBinaryFile(home, c1.generationId());
            byte[] tamperedBin = Arrays.copyOf(elf1, elf1.length);
            tamperedBin[tamperedBin.length - 1] ^= 0x5A;
            Files.write(binFile.toPath(), tamperedBin);
            Updater.Item tamperedItem = new Updater.Item("claude", "Codex CLI");
            CodexFirstRunHelper.checkCodexUpdate(home, filesDir, true, tamperedItem, sameRemote);
            check(tamperedItem.freshness != null && !tamperedItem.freshness.localUsable(),
                "checkCodexUpdate marks localUsable=false on tampered payload bytes even when ELF+16KB align pass");

            // 3. C1: Cross-language computeGenerationId edge parity
            String[] edgeManifests = {
                "{\"version\":\"0.178.0\",\"tag\":\"rust-v0.178.0\",\"codex_version\":\"codex-cli 0.178.0\",\"asset\":\"codex-aarch64-unknown-linux-musl.zst\",\"sha256Bin\":\"" + sha1 + "\",\"sha256Zst\":\"" + "0".repeat(64) + "\",\"sizeBin\":999,\"sizeZst\":555,\"pageSize\":16384,\"compat\":\"\"}",
                "{\"version\":\"0.178.0\",\"tag\":\"rust-v0.178.0\",\"codex_version\":\"codex-cli 0.178.0\",\"asset\":\"codex-aarch64-unknown-linux-musl.zst\",\"sha256Bin\":\"" + sha1 + "\",\"sha256Zst\":\"" + "0".repeat(64) + "\",\"sizeBin\":999,\"sizeZst\":555,\"pageSize\":16384,\"compat\":null}",
                "{\"version\":\"0.178.0\",\"tag\":\"rust-v0.178.0\",\"codex_version\":\"codex-cli 0.178.0\",\"asset\":\"codex-aarch64-unknown-linux-musl.zst\",\"sha256Bin\":\"" + sha1 + "\",\"sha256Zst\":\"" + "0".repeat(64) + "\",\"sizeBin\":0,\"raw_size\":999,\"sizeZst\":0,\"zst_size\":555,\"page_size_align\":0,\"pageSize\":32768,\"compat\":0}"
            };
            for (String em : edgeManifests) {
                Map<String, Object> parsed = ha.chi.neo.ui.model.MiniJson.asObj(ha.chi.neo.ui.model.MiniJson.parse(em));
                String jGen = CodexGenerationStore.computeGenerationId(parsed, sha1);
                String nGen = runNodeInline(home,
                    "import { computeGenerationId } from './gateway/gw/install-codex-gen.mjs';"
                    + "process.stdout.write(computeGenerationId(JSON.parse(process.argv[1])));", em).trim();
                check(jGen.equals(nGen), "edge computeGenerationId parity: java=" + jGen + " node=" + nGen + " manifest=" + em);
            }

            // 4. C2: parseManifest rejects path-traversal asset and unknown schemaVersion > 1
            for (String badAsset : List.of("../evil.zst", "sub/evil.zst", "a\\evil.zst", ".hidden.zst")) {
                byte[] badMan = signManifestJson(kp, "{\"schemaVersion\":1,\"version\":\"0.178.0\",\"asset\":\"" + badAsset.replace("\\", "\\\\") + "\",\"sha256Bin\":\"" + sha1 + "\"}");
                boolean rejected = false;
                try { CodexFirstRunHelper.parseManifest(badMan, pub); }
                catch (java.io.IOException ioe) { rejected = ioe.getMessage() != null && ioe.getMessage().contains("ERR_MANIFEST_INVALID"); }
                check(rejected, "parseManifest rejects traversal asset: " + badAsset);
            }
            byte[] badSchema = signManifestJson(kp, "{\"schemaVersion\":2,\"version\":\"0.178.0\",\"asset\":\"codex.zst\",\"sha256Bin\":\"" + sha1 + "\"}");
            boolean schemaRejected = false;
            try { CodexFirstRunHelper.parseManifest(badSchema, pub); }
            catch (java.io.IOException ioe) { schemaRejected = ioe.getMessage() != null && ioe.getMessage().contains("ERR_UNKNOWN_VERSION"); }
            check(schemaRejected, "parseManifest rejects schemaVersion > 1");
            byte[] okSchema = signManifestJson(kp, "{\"schemaVersion\":1,\"version\":\"0.178.0\",\"asset\":\"codex-aarch64-unknown-linux-musl.zst\",\"sha256Bin\":\"" + sha1 + "\"}");
            CodexFirstRunHelper.RemoteManifest okRm = CodexFirstRunHelper.parseManifest(okSchema, pub);
            check("0.178.0".equals(okRm.version()), "parseManifest accepts schemaVersion=1 and valid asset");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private static void testApi26PidAndProcStatCompatibility() throws Exception {
        long selfPid = CodexGenerationIo.currentPid();
        check(selfPid > 0L, "CodexGenerationIo.currentPid() > 0");
        String selfStart = CodexGenerationIo.readProcStartTime(selfPid);
        check(CodexGenerationIo.isPidAlive(selfPid, selfStart), "currentPid with own startTime is alive");
        check(!CodexGenerationIo.isPidAlive(99999999L, ""), "non-existent pid 99999999 is not alive");
        check(!CodexGenerationIo.isPidAlive(0L, ""), "pid 0 is not alive");

        // /proc/<pid>/stat 解析：进程名含空格和右括号，以及 Z/X 僵尸/死亡态和 startTime 复用校验
        String statTail19 = " 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 ";
        String liveWeird = "123 (my (weird) proc) S" + statTail19 + "987654 0";
        String zombieWeird = "123 (my ) proc) Z" + statTail19 + "987654 0";
        String deadWeird = "123 (my ) proc) X" + statTail19 + "987654 0";
        check(CodexGenerationIo.isProcStatAlive(liveWeird, "987654"), "weird comm S with matching startTime is alive");
        check(!CodexGenerationIo.isProcStatAlive(liveWeird, "111111"), "reused pid with mismatched startTime is not alive");
        check(!CodexGenerationIo.isProcStatAlive(zombieWeird, "987654"), "zombie state Z is not alive");
        check(!CodexGenerationIo.isProcStatAlive(deadWeird, "987654"), "dead state X is not alive");

        // CodexGenerationStore.inspectPointer (via readCurrentGenerationId) 与 UpdaterRepairGuard 无 Files.readString 可正常工作
        Path tmp = Files.createTempDirectory("java-api26-ptr-");
        try {
            File home = tmp.toFile();
            String genId = "b".repeat(64);
            CodexGenerationStore.writeCurrentPointerAtomic(home, genId);
            check(genId.equals(CodexGenerationStore.readCurrentGenerationId(home)),
                "inspectPointer/readCurrentGenerationId reads valid generation without Files.readString");
            check(UpdaterRepairGuard.sameDevkitIdentity(genId, "t1", genId, "t1"),
                "UpdaterRepairGuard class loads and initializes CACHED_BOOT_ID without Files.readString");
        } finally {
            deleteTree(tmp.toFile());
        }
    }

    private record ProcessResult(int code, String stdout, String stderr) {}

    private static String findNodeBin() {
        String env = System.getenv("NODE_BIN");
        if (env != null && !env.isEmpty() && new File(env).canExecute()) return env;
        String prefix = System.getenv("PREFIX");
        if (prefix != null && new File(prefix, "bin/node").canExecute()) return new File(prefix, "bin/node").getPath();
        return "node";
    }

    private static void applyIsolatedTestEnv(ProcessBuilder pb, File home) {
        File ws = new File(home, "ws");
        ws.mkdirs();
        pb.environment().put("CCAPP_TEST", "1");
        pb.environment().put("CCAPP_HOME", home.getAbsolutePath());
        pb.environment().put("HOME", home.getAbsolutePath());
        pb.environment().put("CCAPP_WORKSPACE", ws.getAbsolutePath());
    }

    private static String runNodeInline(File home, String code, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add(findNodeBin());
        cmd.add("--input-type=module");
        cmd.add("-e");
        cmd.add(code);
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        applyIsolatedTestEnv(pb, home);
        pb.redirectErrorStream(false);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        if (rc != 0) throw new AssertionError("node failed rc=" + rc + " err=" + err);
        return out;
    }

    private static Process startNodeProcess(File home, String code, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add(findNodeBin());
        cmd.add("--input-type=module");
        cmd.add("-e");
        cmd.add(code);
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        applyIsolatedTestEnv(pb, home);
        pb.redirectErrorStream(true);
        return pb.start();
    }

    private static String readFirstLine(Process p) throws Exception {
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            return br.readLine();
        }
    }

    private static ProcessResult execNodeScript(String scriptRel, File home, String... extraArgs) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add(findNodeBin());
        cmd.add(scriptRel);
        cmd.addAll(Arrays.asList(extraArgs));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        applyIsolatedTestEnv(pb, home);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        return new ProcessResult(rc, out, err);
    }

    private static byte[] buildElf64(int size, int machine, long pAlign, long pOffset, long pVaddr, byte fill) {
        byte[] raw = new byte[Math.max(size, 256)];
        Arrays.fill(raw, fill);
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(0, (byte) 0x7f);
        buf.put(1, (byte) 'E');
        buf.put(2, (byte) 'L');
        buf.put(3, (byte) 'F');
        buf.put(4, (byte) 2);
        buf.put(5, (byte) 1);
        buf.put(6, (byte) 1);
        buf.putShort(16, (short) 2);
        buf.putShort(18, (short) machine);
        buf.putLong(32, 64L);
        buf.putShort(54, (short) 56);
        buf.putShort(56, (short) 1);
        buf.putInt(64, 1);
        buf.putInt(68, 5);
        buf.putLong(64 + 8, pOffset);
        buf.putLong(64 + 16, pVaddr);
        buf.putLong(64 + 24, pVaddr);
        buf.putLong(64 + 32, size);
        buf.putLong(64 + 40, size);
        buf.putLong(64 + 48, pAlign);
        return raw;
    }

    private static String buildManifestJson(String version, String codexVersion, String shaBin, int sizeBin) {
        return "{\"version\":\"" + version + "\",\"tag\":\"" + version
            + "\",\"codex_version\":\"" + codexVersion
            + "\",\"asset\":\"codex-aarch64-unknown-linux-musl.zst\""
            + ",\"sha256Bin\":\"" + shaBin + "\",\"sha256Zst\":\"" + "0".repeat(64)
            + "\",\"sizeBin\":" + sizeBin + ",\"sizeZst\":1024,\"built_at\":\"2026-12-20T00:00:00Z\"}";
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static KeyPair generateEd25519KeyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static byte[] rawEd25519PublicKey(KeyPair kp) {
        byte[] spki = kp.getPublic().getEncoded();
        return Arrays.copyOfRange(spki, spki.length - 32, spki.length);
    }

    private static byte[] signManifestJson(KeyPair kp, String unsignedJson) throws Exception {
        Map<String, Object> parsed = ha.chi.neo.ui.model.MiniJson.asObj(ha.chi.neo.ui.model.MiniJson.parse(unsignedJson));
        byte[] payload = CodexFirstRunHelper.canonicalManifestPayload(parsed);
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(kp.getPrivate());
        s.update(payload);
        String sigB64 = Base64.getEncoder().encodeToString(s.sign());
        int close = unsignedJson.lastIndexOf('}');
        return (unsignedJson.substring(0, close) + ",\"signature\":\"" + sigB64 + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (!Files.isSymbolicLink(f.toPath())) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }
}
