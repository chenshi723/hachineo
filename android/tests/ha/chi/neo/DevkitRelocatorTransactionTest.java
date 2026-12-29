package ha.chi.neo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * S2.2 (F09) 跨包重定位事务、字节长校验、ZIP 结构化重建、冲突保护、基线摘要保留、活跃锁防强抢与环境归属回归测试。
 * 纯 JVM 可直接编译运行（依赖 Devkit* + MiniJson/JsonWriter + 极简 org.json/Installer 桩或 android.jar）。
 */
public final class DevkitRelocatorTransactionTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + name);
        }
    }

    public static void main(String[] args) throws Exception {
        testRelocationPlanAndUtf8ByteLengthRules();
        testBrokenAndBlockedAliasSymlinks();
        testZipStructuredRebuildAndRejectPreserve();
        testTransactionPhasesSymlinkRecordAndIdempotence();
        testConflictMatrixMissingIdempotentUnmanagedAndManagedBackup();
        testBaselinePreservesOriginalDigestRefusesTamperedState();
        testActiveLockHeldOverTwoMinutesNeverStolenByAge();
        testCrossPkgEnvOwnershipClassificationAndAllDomains();
        testB5InstallerFinishRelocationGate();
        testPythonStdlibRelocationPycacheCleanupAndDataUser0Alias();
        testHealPythonScopingTempSweepCheckpointAndJmodTempSafety();
        testArchiveZipBombAndDuplicateEntryRefusal();

        System.out.println("DevkitRelocatorTransactionTest: passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ── 1. RelocationPlan + UTF-8 字节长校验（10/17/18B、超长、非 ASCII 多字节、别名） ──
    private static void testRelocationPlanAndUtf8ByteLengthRules() throws Exception {
        File tmp = Files.createTempDirectory("reloc-plan-").toFile();
        try {
            File usr17 = new File(tmp, "data/user/0/ha.chi.codnexture/files/usr");
            usr17.mkdirs();
            DevkitCrossPkgRelocator.RelocationPlan plan17 =
                DevkitCrossPkgRelocator.createPlan("ha.chi.neo", "ha.chi.codnexture", usr17, "sha256-devkit-17");
            check("Plan 17B 字段完整",
                "ha.chi.neo".equals(plan17.sourcePackage)
                && "ha.chi.codnexture".equals(plan17.targetPackage)
                && plan17.canonicalRoot.equals(usr17.getPath())
                && "sha256-devkit-17".equals(plan17.devkitSha)
                && plan17.algorithmRev >= 3
                && plan17.targetPkgUtf8Bytes == 17
                && "us".equals(plan17.shortUsrAlias)
                && "hom".equals(plan17.shortHomeAlias)
                && plan17.elfRelocatable
                && plan17.valid);
            check("Plan 17B 包含 /data/data 与 /data/user/0 别名",
                plan17.aliases.contains("/data/data/ha.chi.codnexture/files/usr")
                && plan17.aliases.contains("/data/user/0/ha.chi.codnexture/files/usr")
                && plan17.aliases.contains("/data/data/ha.chi.codnexture/us")
                && plan17.aliases.contains("/data/user/0/ha.chi.codnexture/us"));

            // 10 字节等长包名（无需短软链）
            File usr10 = new File(tmp, "data/user/0/a.bb.ccccc/files/usr");
            usr10.mkdirs();
            DevkitCrossPkgRelocator.RelocationPlan plan10 =
                DevkitCrossPkgRelocator.createPlan("ha.chi.neo", "a.bb.ccccc", usr10, "sha10");
            check("Plan 10B 直接等长 files/usr & files/home",
                plan10.targetPkgUtf8Bytes == 10
                && "files/usr".equals(plan10.shortUsrAlias)
                && "files/home".equals(plan10.shortHomeAlias)
                && plan10.elfRelocatable);

            // 18 字节边界包名（u / hm）
            File usr18 = new File(tmp, "data/user/0/ha.chi.codnexture1/files/usr");
            usr18.mkdirs();
            DevkitCrossPkgRelocator.RelocationPlan plan18 =
                DevkitCrossPkgRelocator.createPlan("ha.chi.neo", "ha.chi.codnexture1", usr18, "sha18");
            check("Plan 18B 边界短别名 u/hm 且等长",
                plan18.targetPkgUtf8Bytes == 18
                && "u".equals(plan18.shortUsrAlias)
                && "hm".equals(plan18.shortHomeAlias)
                && plan18.elfRelocatable);

            // 19 字节及超长 25 字节包名：ELF 不可通用等长重定位
            File usr19 = new File(tmp, "data/user/0/ha.chi.codnexture19/files/usr");
            usr19.mkdirs();
            DevkitCrossPkgRelocator.RelocationPlan plan19 =
                DevkitCrossPkgRelocator.createPlan("ha.chi.neo", "ha.chi.codnexture19", usr19, "sha19");
            check("Plan 19B shortUsrAlias=null 且 elfRelocatable=false",
                plan19.targetPkgUtf8Bytes == 19 && plan19.shortUsrAlias == null && !plan19.elfRelocatable);

            // UTF-16 长度 <= 18 但 UTF-8 字节长 > 18（例如 14 字符含 3 个中文字符 = 11 + 9 = 20 字节）
            String multibytePkg = "ha.chi.测测试试123"; // 10 ASCII + 4*3=12 UTF-8 => 22 bytes, 14 chars!
            check("UTF-8 字节长校验拒绝多字节超长包名（14 char / 22 UTF-8 bytes）",
                multibytePkg.length() <= 18
                && multibytePkg.getBytes(StandardCharsets.UTF_8).length > 18
                && DevkitCrossPkgRelocator.shortUsrName(multibytePkg) == null
                && DevkitCrossPkgRelocator.shortHomeName(multibytePkg) == null);

            // 超长包名（25B）遇到含旧包路径的 ELF：必须保留原件并拒绝提交 MARKER_V2
            String longPkg = "com.example.very.long.pkg";
            File longData = new File(tmp, "data/user/0/" + longPkg);
            File longUsr = new File(longData, "files/usr");
            File longHome = new File(longData, "files/home");
            new File(longUsr, "bin").mkdirs();
            longHome.mkdirs();
            byte[] elfOrig = concat(elfHead(), ascii("/data/data/ha.chi.neo/files/usr/bin/sh\0"));
            File elfFile = new File(longUsr, "bin/unreloc-elf");
            Files.write(elfFile.toPath(), elfOrig);

            boolean committedLong = DevkitCrossPkgRelocator.migrateExistingInstall(longData, longUsr, longHome, longPkg);
            check("25B 超长包含旧包 ELF 拒绝提交 MARKER_V2",
                !committedLong && !new File(longUsr, DevkitCrossPkgRelocator.MARKER_V2).exists());
            check("25B 超长包 ELF 保留原件逐字节不变",
                Arrays.equals(elfOrig, Files.readAllBytes(elfFile.toPath())));
            Map<String, Object> txLong = DevkitCrossPkgRelocator.readTransactionState(longUsr);
            check("25B 超长包在事务日志中记录 refusal 与 failed 状态",
                txLong != null && "failed".equals(txLong.get("phase")) && listSize(txLong.get("refusals")) >= 1);
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 2. 失效/旧包短别名软链修复与被非空目录阻塞时的拒绝保护 ──
    private static void testBrokenAndBlockedAliasSymlinks() throws Exception {
        File tmp = Files.createTempDirectory("reloc-alias-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmp, "data/user/0/" + pkg);
            File usrDir = new File(dataDir, "files/usr");
            File homeDir = new File(dataDir, "files/home");
            new File(usrDir, "bin").mkdirs();
            homeDir.mkdirs();

            // 预置失效短软链 us -> /data/data/ha.chi.neo/files/usr（旧包死链）
            Files.createSymbolicLink(new File(dataDir, "us").toPath(), Paths.get("/data/data/ha.chi.neo/files/usr"));
            byte[] elfBytes = concat(elfHead(), ascii("/data/user/0/ha.chi.neo/files/usr/lib/x\0"));
            Files.write(new File(usrDir, "bin/app").toPath(), elfBytes);

            boolean ok = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
            check("旧失效短软链被安全修复并完成迁移",
                ok && "files/usr".equals(Files.readSymbolicLink(new File(dataDir, "us").toPath()).toString())
                && new File(dataDir, "us/bin/app").isFile());

            // 场景 B：dataDir/us 被非空目录阻塞，无法建立有效等长别名 → 保留 ELF 原件并拒绝落 MARKER_V2
            File dataB = new File(tmp, "blocked/" + pkg);
            File usrB = new File(dataB, "files/usr");
            File homeB = new File(dataB, "files/home");
            new File(usrB, "bin").mkdirs();
            homeB.mkdirs();
            File blocker = new File(dataB, "us");
            blocker.mkdirs();
            Files.write(new File(blocker, "keep.txt").toPath(), ascii("BLOCKER"));
            byte[] elfB = concat(elfHead(), ascii("/data/data/ha.chi.neo/files/usr/bin/a\0"));
            File elfBFile = new File(usrB, "bin/a");
            Files.write(elfBFile.toPath(), elfB);

            boolean okB = DevkitCrossPkgRelocator.migrateExistingInstall(dataB, usrB, homeB, pkg);
            check("别名被非空目录阻塞时拒绝改写 ELF 且禁落 MARKER_V2",
                !okB
                && !new File(usrB, DevkitCrossPkgRelocator.MARKER_V2).exists()
                && Arrays.equals(elfB, Files.readAllBytes(elfBFile.toPath()))
                && new File(blocker, "keep.txt").isFile());
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 3. ZIP 结构化重建（有效 ZIP/JMOD 重建+CRC 校验；无命中原样保留；损坏/加密 ZIP 保留原件并拒绝） ──
    private static void testZipStructuredRebuildAndRejectPreserve() throws Exception {
        File tmp = Files.createTempDirectory("reloc-zip-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmp, "data/user/0/" + pkg);
            File usrDir = new File(dataDir, "files/usr");
            File homeDir = new File(dataDir, "files/home");
            new File(usrDir, "share/java").mkdirs();
            new File(usrDir, "libexec/devkit").mkdirs();
            homeDir.mkdirs();

            // 1) 含文本配置与内嵌 ELF 的标准 JAR（DEFLATED + STORED）
            File jarFile = new File(usrDir, "share/java/tool.jar");
            byte[] innerElf = concat(elfHead(), ascii("/data/data/ha.chi.neo/files/usr/lib/libz.so\0"));
            byte[] jarOrig = buildTestZip(new String[][] {
                { "META-INF/config.properties", "prefix=/data/data/ha.chi.neo/files/usr\nhome=/data/user/0/ha.chi.neo/files/home\n", "deflate" },
                { "stored.txt", "BIN=/data/data/ha.chi.neo/files/usr/bin\n", "store" },
            }, "native/helper.so", innerElf);
            Files.write(jarFile.toPath(), jarOrig);

            // 2) 无旧包路径命中的干净 JAR（必须逐字节原样保留）
            File cleanJar = new File(usrDir, "share/java/clean.jar");
            byte[] cleanOrig = buildTestZip(new String[][] {
                { "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n", "deflate" },
            }, null, null);
            Files.write(cleanJar.toPath(), cleanOrig);

            // 3) 写入原始 MANIFEST
            String man = sha256Of(jarOrig) + " " + jarOrig.length + " share/java/tool.jar\n"
                + sha256Of(cleanOrig) + " " + cleanOrig.length + " share/java/clean.jar\n";
            Files.write(new File(usrDir, "libexec/devkit/MANIFEST").toPath(), man.getBytes(StandardCharsets.UTF_8));

            boolean ok = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
            check("有效 JAR 结构化重建成功并落 MARKER_V2",
                ok && new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).isFile());
            check("无命中 clean.jar 逐字节不变",
                Arrays.equals(cleanOrig, Files.readAllBytes(cleanJar.toPath())));

            // 用标准 ZipFile 读取重建后的 tool.jar 并校验文本用规范路径、ELF 用等长别名、CRC 完好
            try (ZipFile zf = new ZipFile(jarFile)) {
                String cfg = new String(zf.getInputStream(zf.getEntry("META-INF/config.properties")).readAllBytes(), StandardCharsets.UTF_8);
                String stored = new String(zf.getInputStream(zf.getEntry("stored.txt")).readAllBytes(), StandardCharsets.UTF_8);
                byte[] elfOut = zf.getInputStream(zf.getEntry("native/helper.so")).readAllBytes();
                check("ZIP 内文本改写为规范路径（非等长短链）",
                    cfg.contains("prefix=" + usrDir.getPath()) && cfg.contains("home=" + homeDir.getPath())
                    && stored.equals("BIN=" + usrDir.getPath() + "/bin\n"));
                check("ZIP 内 ELF 等长改写为短别名且长度不变",
                    elfOut.length == innerElf.length
                    && new String(elfOut, StandardCharsets.ISO_8859_1).contains("/data/data/" + pkg + "/us/lib/libz.so\0"));
            }
            byte[] jarNew = Files.readAllBytes(jarFile.toPath());
            String localMan = Files.readString(new File(usrDir, ".devkit-manifest").toPath());
            check(".devkit-manifest 同步更新重建后 JAR 的 SHA-256 与长度",
                localMan.contains(sha256Of(jarNew) + " " + jarNew.length + " share/java/tool.jar"));

            // 4) 损坏 ZIP 必须保留原件并拒绝提交
            File badData = new File(tmp, "badzip/" + pkg);
            File badUsr = new File(badData, "files/usr");
            File badHome = new File(badData, "files/home");
            new File(badUsr, "share/java").mkdirs();
            badHome.mkdirs();
            byte[] corruptZip = new byte[] { 'P', 'K', 3, 4, 0x14, 0, 0, 0, 8, 0, 0, 0, 0, 0, 1, 2, 3 };
            File corruptFile = new File(badUsr, "share/java/broken.zip");
            Files.write(corruptFile.toPath(), corruptZip);

            boolean badOk = DevkitCrossPkgRelocator.migrateExistingInstall(badData, badUsr, badHome, pkg);
            check("损坏 ZIP 保留原件逐字节不变并拒绝落 MARKER_V2",
                !badOk
                && Arrays.equals(corruptZip, Files.readAllBytes(corruptFile.toPath()))
                && !new File(badUsr, DevkitCrossPkgRelocator.MARKER_V2).exists());
            Map<String, Object> badTx = DevkitCrossPkgRelocator.readTransactionState(badUsr);
            check("损坏 ZIP 在事务状态中记录 refusal",
                badTx != null && "failed".equals(badTx.get("phase")) && listSize(badTx.get("refusals")) >= 1);
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 4. 事务阶段（pending → payloadVerified → metadataRebased → fullVerified → committed）+ 软链旧目标记录 + 幂等 ──
    private static void testTransactionPhasesSymlinkRecordAndIdempotence() throws Exception {
        File tmp = Files.createTempDirectory("reloc-tx-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmp, "data/user/0/" + pkg);
            File usrDir = new File(dataDir, "files/usr");
            File homeDir = new File(dataDir, "files/home");
            new File(usrDir, "bin").mkdirs();
            new File(usrDir, "libexec/devkit").mkdirs();
            homeDir.mkdirs();

            File sh = new File(usrDir, "bin/run.sh");
            byte[] shOrig = "#!/data/data/ha.chi.neo/files/usr/bin/sh\necho ok\n".getBytes(StandardCharsets.UTF_8);
            Files.write(sh.toPath(), shOrig);
            Path sym = new File(usrDir, "bin/sh-alias").toPath();
            String oldTarget = "/data/data/ha.chi.neo/files/usr/bin/run.sh";
            Files.createSymbolicLink(sym, Paths.get(oldTarget));
            Files.write(new File(usrDir, "libexec/devkit/MANIFEST").toPath(),
                (sha256Of(shOrig) + " " + shOrig.length + " bin/run.sh\n").getBytes(StandardCharsets.UTF_8));

            List<String> phases = new ArrayList<>();
            boolean ok = DevkitCrossPkgRelocator.migrateExistingInstallWithObserver(
                dataDir, usrDir, homeDir, pkg, null, null, phases::add);
            check("事务严格按 5 阶段推进 pending -> payloadVerified -> metadataRebased -> fullVerified -> committed",
                ok && Arrays.asList("pending", "payloadVerified", "metadataRebased", "fullVerified", "committed").equals(phases));

            Map<String, Object> tx = DevkitCrossPkgRelocator.readTransactionState(usrDir);
            check("持久化事务状态 phase=committed 且包含 plan 与 entries",
                tx != null && "committed".equals(tx.get("phase")) && tx.get("plan") instanceof Map);

            boolean sawSymRecord = false;
            if (tx != null && tx.get("entries") instanceof List<?> entries) {
                for (Object o : entries) {
                    if (o instanceof Map<?, ?> m && "bin/sh-alias".equals(m.get("rel"))) {
                        sawSymRecord = "symlink".equals(m.get("entryType"))
                            && oldTarget.equals(m.get("oldLinkTarget"))
                            && (usrDir.getPath() + "/bin/run.sh").equals(m.get("newLinkTarget"));
                    }
                }
            }
            check("软链记录旧目标并在锁内重建复验",
                sawSymRecord && Files.isSymbolicLink(sym)
                && (usrDir.getPath() + "/bin/run.sh").equals(Files.readSymbolicLink(sym).toString()));

            // 幂等性：重复运行文件与摘要严格不变
            String digestBefore = sha256Of(Files.readAllBytes(sh.toPath()));
            String manBefore = Files.readString(new File(usrDir, ".devkit-manifest").toPath());
            boolean second = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
            check("二次运行幂等返回 false 且文件与摘要严格不变",
                !second
                && digestBefore.equals(sha256Of(Files.readAllBytes(sh.toPath())))
                && manBefore.equals(Files.readString(new File(usrDir, ".devkit-manifest").toPath())));
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 5. 冲突矩阵：缺目标复制复核 / 同内容幂等 / 同名异内容未受管保留双方禁落 marker / 受管且有备份安全替换 ──
    private static void testConflictMatrixMissingIdempotentUnmanagedAndManagedBackup() throws Exception {
        File tmp = Files.createTempDirectory("reloc-conflict-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            // 5A. 同名异内容且未受管：必须保留双方、报冲突、禁止落 MARKER_V2
            File dA = new File(tmp, "unmanaged/data/user/0/" + pkg);
            File uA = new File(dA, "files/usr"), hA = new File(dA, "files/home");
            String oldMir = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/m";
            String newMir = "lib/racket/compiled/data/user/0/" + pkg + "/files/usr/m";
            new File(uA, oldMir).mkdirs();
            new File(uA, newMir).mkdirs();
            hA.mkdirs();
            byte[] srcMissingBytes = ascii("MISSING-DST-PAYLOAD");
            byte[] sameBytes = ascii("IDENTICAL-CONTENT");
            byte[] srcConflict = ascii("SRC-FROM-OLD-MIRROR");
            byte[] dstUserEdited = ascii("USER-EDITED-UNMANAGED-DST");
            Files.write(new File(uA, oldMir + "/fresh.zo").toPath(), srcMissingBytes);
            Files.write(new File(uA, oldMir + "/same.zo").toPath(), sameBytes);
            Files.write(new File(uA, newMir + "/same.zo").toPath(), sameBytes);
            Files.write(new File(uA, oldMir + "/clash.zo").toPath(), srcConflict);
            Files.write(new File(uA, newMir + "/clash.zo").toPath(), dstUserEdited);

            boolean okA = DevkitCrossPkgRelocator.migrateExistingInstall(dA, uA, hA, pkg);
            check("未受管同名异内容冲突时禁止落 MARKER_V2",
                !okA && !new File(uA, DevkitCrossPkgRelocator.MARKER_V2).exists());
            check("缺目标项已复制复核且同内容项幂等完成",
                Arrays.equals(srcMissingBytes, Files.readAllBytes(new File(uA, newMir + "/fresh.zo").toPath()))
                && !new File(uA, oldMir + "/fresh.zo").exists()
                && Arrays.equals(sameBytes, Files.readAllBytes(new File(uA, newMir + "/same.zo").toPath()))
                && !new File(uA, oldMir + "/same.zo").exists());
            check("未受管同名异内容冲突保留双方原件不变",
                Arrays.equals(srcConflict, Files.readAllBytes(new File(uA, oldMir + "/clash.zo").toPath()))
                && Arrays.equals(dstUserEdited, Files.readAllBytes(new File(uA, newMir + "/clash.zo").toPath())));
            Map<String, Object> txA = DevkitCrossPkgRelocator.readTransactionState(uA);
            check("未受管冲突写入 tx conflicts 且 phase=failed",
                txA != null && "failed".equals(txA.get("phase")) && listSize(txA.get("conflicts")) >= 1);

            // 5B. 同名异内容但目标被原始 MANIFEST 证明受管：先落备份再安全替换并可提交
            File dB = new File(tmp, "managed/data/user/0/" + pkg);
            File uB = new File(dB, "files/usr"), hB = new File(dB, "files/home");
            new File(uB, oldMir).mkdirs();
            new File(uB, newMir).mkdirs();
            new File(uB, "libexec/devkit").mkdirs();
            hB.mkdirs();
            byte[] srcNewer = ascii("SRC-MANAGED-NEW");
            byte[] dstManagedOld = ascii("DST-MANAGED-OLD");
            Files.write(new File(uB, oldMir + "/m.zo").toPath(), srcNewer);
            Files.write(new File(uB, newMir + "/m.zo").toPath(), dstManagedOld);
            // 原始 MANIFEST 证明 dstManagedOld 是受管文件
            Files.write(new File(uB, "libexec/devkit/MANIFEST").toPath(),
                (sha256Of(dstManagedOld) + " " + dstManagedOld.length + " " + newMir + "/m.zo\n").getBytes(StandardCharsets.UTF_8));

            boolean okB = DevkitCrossPkgRelocator.migrateExistingInstall(dB, uB, hB, pkg);
            check("受管目标经备份后安全替换并成功提交",
                okB && new File(uB, DevkitCrossPkgRelocator.MARKER_V2).isFile()
                && Arrays.equals(srcNewer, Files.readAllBytes(new File(uB, newMir + "/m.zo").toPath()))
                && !new File(uB, oldMir + "/m.zo").exists());
            File backupRoot = new File(uB, DevkitCrossPkgRelocator.CONFLICT_BACKUP_DIR);
            boolean backupFound = findFileContainingBytes(backupRoot, dstManagedOld);
            check("受管替换前已保留目标内容备份文件", backupFound);
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 6. 保留原始来源摘要：绝不把被篡改/异常现状重算为可信基线 ──
    private static void testBaselinePreservesOriginalDigestRefusesTamperedState() throws Exception {
        File tmp = Files.createTempDirectory("reloc-baseline-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmp, "data/user/0/" + pkg);
            File usrDir = new File(dataDir, "files/usr");
            File homeDir = new File(dataDir, "files/home");
            new File(usrDir, "bin").mkdirs();
            new File(usrDir, "libexec/devkit").mkdirs();
            homeDir.mkdirs();

            byte[] origScript = "#!/data/data/ha.chi.neo/files/usr/bin/sh\necho safe\n".getBytes(StandardCharsets.UTF_8);
            String origLine = sha256Of(origScript) + " " + origScript.length + " bin/check.sh\n";
            Files.write(new File(usrDir, "libexec/devkit/MANIFEST").toPath(), origLine.getBytes(StandardCharsets.UTF_8));

            // 模拟磁盘上已被篡改且恰好含本包前缀的异常文件，同时存在 .pending 触发崩溃恢复扫描
            byte[] tampered = ("#!" + usrDir.getPath() + "/bin/sh\n# TAMPERED_MALICIOUS_PAYLOAD\n").getBytes(StandardCharsets.UTF_8);
            Files.write(new File(usrDir, "bin/check.sh").toPath(), tampered);
            Files.write(new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2_PENDING).toPath(), (pkg + "\n").getBytes(StandardCharsets.UTF_8));

            boolean ok = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
            check("发现无法归因到原始摘要的异常现状时拒绝落 MARKER_V2",
                !ok && !new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).exists());
            File localMan = new File(usrDir, ".devkit-manifest");
            String localContent = localMan.isFile() ? Files.readString(localMan.toPath()) : "";
            check("绝不把被篡改文件哈希写进 .devkit-manifest 基线",
                !localContent.contains(sha256Of(tampered)));
            check("原始 libexec/devkit/MANIFEST 来源摘要完好保留",
                origLine.equals(Files.readString(new File(usrDir, "libexec/devkit/MANIFEST").toPath())));
            Map<String, Object> tx = DevkitCrossPkgRelocator.readTransactionState(usrDir);
            check("事务日志记录 baseline_mismatch 冲突",
                tx != null && "failed".equals(tx.get("phase")) && listSize(tx.get("conflicts")) >= 1);
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 7. 活跃持锁 > 2 分钟（甚至 10 分钟）绝不按年龄强抢 ──
    private static void testActiveLockHeldOverTwoMinutesNeverStolenByAge() throws Exception {
        File tmp = Files.createTempDirectory("reloc-lock-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmp, "data/user/0/" + pkg);
            File usrDir = new File(dataDir, "files/usr");
            File homeDir = new File(dataDir, "files/home");
            String oldMir = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/x";
            new File(usrDir, oldMir).mkdirs();
            new File(usrDir, "bin").mkdirs();
            new File(usrDir, "tmp").mkdirs();
            homeDir.mkdirs();
            Files.write(new File(usrDir, oldMir + "/a.zo").toPath(), ascii("LOCK-TEST"));
            Files.write(new File(usrDir, "bin/s.sh").toPath(), ascii("#!/data/data/ha.chi.neo/files/usr/bin/sh\n"));

            // A) 事务迁移锁：持锁并将锁文件 mtime 调回 10 分钟前（>> 2 分钟）
            try (DevkitRelocIo.RelocLock txLock = DevkitRelocIo.tryAcquireExclusiveLock(
                    new File(usrDir, "tmp/.devkit-reloc.lock"), DevkitNestedMirrorRelocator.HEAL_LOCK_STALE_MS)) {
                check("首次获取事务排他锁成功", txLock != null);
                long tenMinAgo = System.currentTimeMillis() - 600_000L;
                new File(usrDir, "tmp/.devkit-reloc.lock").setLastModified(tenMinAgo);
                new File(usrDir, "tmp/.devkit-reloc.lock.flock").setLastModified(tenMinAgo);

                boolean stolen = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
                check("事务锁持有 > 2 分钟（10 分钟）绝不按年龄强抢",
                    !stolen && !new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).exists());
            }

            // B) 镜像自愈锁：持锁并将锁文件 mtime 调回 10 分钟前（>> 2 分钟）
            try (DevkitRelocIo.RelocLock healLock = DevkitRelocIo.tryAcquireExclusiveLock(
                    new File(usrDir, "tmp/.mirror-heal.lock"), DevkitNestedMirrorRelocator.HEAL_LOCK_STALE_MS)) {
                check("首次获取镜像自愈排他锁成功", healLock != null);
                long tenMinAgo = System.currentTimeMillis() - 600_000L;
                new File(usrDir, "tmp/.mirror-heal.lock").setLastModified(tenMinAgo);
                new File(usrDir, "tmp/.mirror-heal.lock.flock").setLastModified(tenMinAgo);

                int healed = DevkitNestedMirrorRelocator.healNestedMirrors(usrDir, pkg);
                check("镜像自愈锁持有 > 2 分钟（10 分钟）绝不按年龄强抢",
                    healed == 0 && new File(usrDir, oldMir + "/a.zo").isFile());
            }

            // 锁释放后恢复正常迁移与提交
            boolean afterRelease = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
            check("活跃锁释放后正常完成迁移并落 MARKER_V2",
                afterRelease && new File(usrDir, DevkitCrossPkgRelocator.MARKER_V2).isFile());
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 8. DevkitCrossPkgEnv 最终合并环境归属校验（系统/应用托管/用户显式/异包阻断 + 全 7 域） ──
    private static void testCrossPkgEnvOwnershipClassificationAndAllDomains() throws Exception {
        File tmp = Files.createTempDirectory("reloc-env-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File filesDir = new File(tmp, "data/user/0/" + pkg + "/files");
            File usr = new File(filesDir, "usr");
            new File(usr, "lib/ossl-modules").mkdirs();
            new File(usr, "lib/gawk").mkdirs();
            new File(usr, "lib/jvm/java-21-openjdk/bin").mkdirs();
            new File(usr, "etc/tls/certs").mkdirs();
            new File(usr, "etc/fonts").mkdirs();
            new File(usr, "etc/ImageMagick-7").mkdirs();
            new File(usr, "libexec/git-core").mkdirs();
            new File(usr, "share/git-core/templates").mkdirs();
            new File(usr, "share/terminfo").mkdirs();
            new File(usr, "share/misc").mkdirs();
            new File(usr, "share/awk").mkdirs();
            new File(usr, "include/node").mkdirs();
            new File(usr, "glibc/lib").mkdirs();
            new File(usr, "bin").mkdirs();
            Files.writeString(new File(usr, "etc/tls/cert.pem").toPath(), "APP-CA\n");
            Files.writeString(new File(usr, "etc/tls/openssl.cnf").toPath(), "APP-OSSL\n");
            Files.writeString(new File(usr, "etc/fonts/fonts.conf").toPath(), "<fontconfig/>\n");
            Files.writeString(new File(usr, "share/misc/magic.mgc").toPath(), "MAGIC\n");
            Files.writeString(new File(usr, "lib/jvm/java-21-openjdk/bin/java").toPath(), "#!/bin/sh\n");
            Files.writeString(new File(usr, "glibc/lib/ld-linux-aarch64.so.1").toPath(), "LDSO");
            Files.writeString(new File(usr, "bin/bash").toPath(), "#!/bin/sh\n");

            // 用户有效自定义 CA（位于当前包 $HOME 下，而非 $PREFIX 托管目录）
            File homeDir = new File(filesDir, "home");
            homeDir.mkdirs();
            File customCa = new File(homeDir, "user-corp-ca.pem");
            Files.writeString(customCa.toPath(), "-----BEGIN CERTIFICATE-----\nCUSTOM\n-----END CERTIFICATE-----\n");

            // 归属分类验证
            check("归属分类区分 system / app_managed / user_explicit / foreign_pkg",
                DevkitCrossPkgEnv.EnvOwner.SYSTEM_PROVIDED == DevkitCrossPkgEnv.classifyOwner("/system/fonts", usr, pkg)
                && DevkitCrossPkgEnv.EnvOwner.APP_MANAGED == DevkitCrossPkgEnv.classifyOwner(new File(usr, "etc/tls/cert.pem").getPath(), usr, pkg)
                && DevkitCrossPkgEnv.EnvOwner.USER_EXPLICIT == DevkitCrossPkgEnv.classifyOwner(customCa.getPath(), usr, pkg)
                && DevkitCrossPkgEnv.EnvOwner.FOREIGN_PKG == DevkitCrossPkgEnv.classifyOwner("/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem", usr, pkg));

            Map<String, String> env = new LinkedHashMap<>();
            // 1) 有效用户自定义 CA → 必须保留！
            env.put("SSL_CERT_FILE", customCa.getPath());
            // 2) 失效显式路径 → 必须产生结构化诊断！
            env.put("CURL_CA_BUNDLE", new File(homeDir, "missing-user-ca.pem").getPath());
            // 3) 旧包污染路径（绝不允许覆盖或残留在新包环境！）
            env.put("GIT_EXEC_PATH", "/data/data/ha.chi.neo/files/usr/libexec/git-core");
            env.put("JAVA_HOME", "/data/data/ha.chi.neo/files/usr/lib/jvm/java-21-openjdk");
            env.put("npm_config_nodedir", "/data/data/ha.chi.neo/files/usr");
            env.put("TERMINFO", "/data/data/ha.chi.neo/files/usr/share/terminfo");
            env.put("FONTCONFIG_FILE", "/data/data/ha.chi.neo/files/usr/etc/fonts/fonts.conf");
            env.put("LD_LIBRARY_PATH", "/data/data/ha.chi.neo/files/usr/lib:/system/lib64");
            env.put("CCAPP_LOADER", "/data/data/ha.chi.neo/files/usr/glibc/lib/ld-linux-aarch64.so.1");
            env.put("CCAPP_GLIBC_LIB", "/data/data/ha.chi.neo/files/usr/glibc/lib");
            env.put("SHELL", "/data/data/ha.chi.neo/files/usr/bin/bash");
            env.put("TYPST_FONT_PATHS", "/system/fonts");

            DevkitCrossPkgEnv.EnvReport report = DevkitCrossPkgEnv.applyWithReport(env, usr, pkg, "ha.chi.neo");
            check("保留有效用户自定义 SSL_CERT_FILE",
                customCa.getPath().equals(env.get("SSL_CERT_FILE"))
                && DevkitCrossPkgEnv.EnvOwner.USER_EXPLICIT == report.ownership.get("SSL_CERT_FILE"));
            check("保留系统提供 TYPST_FONT_PATHS",
                "/system/fonts".equals(env.get("TYPST_FONT_PATHS"))
                && DevkitCrossPkgEnv.EnvOwner.SYSTEM_PROVIDED == report.ownership.get("TYPST_FONT_PATHS"));
            check("失效显式路径 CURL_CA_BUNDLE 输出明确诊断",
                report.hasDiagnostic("CURL_CA_BUNDLE", "invalid_explicit_path"));
            check("全部旧包路径被替换为新包值（Git/Java/npm/TERMINFO/Fonts/Launchers）",
                new File(usr, "libexec/git-core").getPath().equals(env.get("GIT_EXEC_PATH"))
                && new File(usr, "lib/jvm/java-21-openjdk").getPath().equals(env.get("JAVA_HOME"))
                && usr.getPath().equals(env.get("npm_config_nodedir"))
                && new File(usr, "share/terminfo").getPath().equals(env.get("TERMINFO"))
                && new File(usr, "etc/fonts/fonts.conf").getPath().equals(env.get("FONTCONFIG_FILE"))
                && new File(usr, "glibc/lib/ld-linux-aarch64.so.1").getPath().equals(env.get("CCAPP_LOADER"))
                && new File(usr, "glibc/lib").getPath().equals(env.get("CCAPP_GLIBC_LIB"))
                && new File(usr, "bin/bash").getPath().equals(env.get("SHELL")));
            check("LD_LIBRARY_PATH 清除旧包段且等长可重定位包不全局注入本包 lib（保留 /system/lib64）",
                "/system/lib64".equals(env.get("LD_LIBRARY_PATH"))
                && !DevkitCrossPkgEnv.needsFallbackLdLibraryPath(pkg, "ha.chi.neo")
                && report.hasDiagnostic("LD_LIBRARY_PATH", "scrubbed_foreign_segment"));
            // 非可等长重定位超长跨包（>18B）：必须保留全局 LD_LIBRARY_PATH=$PREFIX/lib 兜底
            String longPkg = "com.example.very.long.pkg";
            Map<String, String> longEnv = new LinkedHashMap<>();
            longEnv.put("LD_LIBRARY_PATH", "/data/data/ha.chi.neo/files/usr/lib:/system/lib64");
            DevkitCrossPkgEnv.EnvReport longRep = DevkitCrossPkgEnv.applyWithReport(longEnv, usr, longPkg, "ha.chi.neo");
            check("超长不可等长重定位跨包保留 LD_LIBRARY_PATH=$PREFIX/lib 兜底并清除旧包段",
                DevkitCrossPkgEnv.needsFallbackLdLibraryPath(longPkg, "ha.chi.neo")
                && Arrays.asList(longEnv.get("LD_LIBRARY_PATH").split(":")).equals(
                    Arrays.asList(new File(usr, "lib").getPath(), "/system/lib64"))
                && longRep.hasDiagnostic("LD_LIBRARY_PATH", "scrubbed_foreign_segment"));
            check("未设置的同族 CA 变量补齐为本包 CA 证书",
                new File(usr, "etc/tls/cert.pem").getPath().equals(env.get("GIT_SSL_CAINFO"))
                && new File(usr, "etc/tls/cert.pem").getPath().equals(env.get("NODE_EXTRA_CA_CERTS")));
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 9. B5: Installer.finish() 必须消费 RelocateStats 并严守 .devkit-ok / .devkit-pending / usr.old 闸门 ──
    private static void testB5InstallerFinishRelocationGate() throws Exception {
        File tmp = Files.createTempDirectory("reloc-b5-finish-").toFile();
        try {
            // 9A. 存在未受管冲突时，Installer.finish() 必须抛可重试 IOException，禁止写 .devkit-ok 与模块 .ok，保留 .devkit-pending 与 usr.old
            String pkg = "ha.chi.codnexture";
            File dataA = new File(tmp, "fail/data/user/0/" + pkg);
            File filesA = new File(dataA, "files");
            File usrA = new File(filesA, "usr");
            File homeA = new File(filesA, "home");
            File oldA = new File(filesA, "usr.old");
            String oldMir = "lib/racket/compiled/data/data/ha.chi.neo/files/usr/m";
            String newMir = "lib/racket/compiled/data/user/0/" + pkg + "/files/usr/m";
            new File(usrA, oldMir).mkdirs();
            new File(usrA, newMir).mkdirs();
            new File(usrA, "libexec/devkit/modules/cli").mkdirs();
            homeA.mkdirs();
            new File(oldA, "bin").mkdirs();
            new File(oldA, "libexec/devkit").mkdirs();
            Files.writeString(new File(oldA, "bin/old-tool").toPath(), "KEEP_OLD_USR\n");
            Files.writeString(new File(oldA, "libexec/devkit/MANIFEST").toPath(), "x 13 bin/old-tool\n");
            Files.writeString(new File(usrA, oldMir + "/clash.zo").toPath(), "SRC");
            Files.writeString(new File(usrA, newMir + "/clash.zo").toPath(), "USER_DST");
            File pendA = new File(usrA, Installer.PENDING);
            Files.writeString(pendA.toPath(),
                "{\"base\":\"https://example.invalid/devkit-2026.12.20\",\"sha256\":\"" + "a".repeat(64) + "\",\"modules\":[\"cli\"]}\n");
            Files.writeString(new File(usrA, Installer.MODULES_JSON).toPath(),
                "{\"modules\":[{\"id\":\"cli\",\"kind\":\"module\",\"dir\":\"libexec/devkit/modules/cli\"}]}\n");

            boolean threwA = false;
            String errMsgA = "";
            try {
                invokeInstallerFinish(filesA, usrA, homeA, pkg);
            } catch (IOException ioe) {
                threwA = true;
                errMsgA = String.valueOf(ioe.getMessage());
            }
            check("B5 冲突时 Installer.finish() 抛出可重试 IOException",
                threwA && errMsgA.contains("retryable"));
            check("B5 冲突时绝不写入 .devkit-ok 与 .devkit-crosspkg-v2",
                !new File(usrA, ".devkit-ok").exists()
                && !new File(usrA, DevkitCrossPkgRelocator.MARKER_V2).exists()
                && !new File(usrA, "libexec/devkit/modules/cli/.ok").exists());
            check("B5 冲突时完整保留 .devkit-pending 与 usr.old",
                pendA.isFile() && oldA.isDirectory() && new File(oldA, "bin/old-tool").isFile());

            // 9B. 超长包含旧包 ELF 触发 refusal 时，同样阻断 .devkit-ok 并保留 .devkit-pending 与 usr.old
            String longPkg = "com.example.very.long.pkg";
            File dataB = new File(tmp, "refusal/data/user/0/" + longPkg);
            File filesB = new File(dataB, "files");
            File usrB = new File(filesB, "usr");
            File homeB = new File(filesB, "home");
            File oldB = new File(filesB, "usr.old");
            new File(usrB, "bin").mkdirs();
            homeB.mkdirs();
            oldB.mkdirs();
            Files.write(new File(usrB, "bin/unreloc").toPath(), concat(elfHead(), ascii("/data/data/ha.chi.neo/files/usr/bin/sh\0")));
            File pendB = new File(usrB, Installer.PENDING);
            Files.writeString(pendB.toPath(), "{\"base\":\"https://example.invalid/devkit-2026.12.20\",\"sha256\":\"" + "b".repeat(64) + "\"}\n");

            boolean threwB = false;
            try {
                invokeInstallerFinish(filesB, usrB, homeB, longPkg);
            } catch (IOException ioe) {
                threwB = true;
            }
            check("B5 refusal 时 Installer.finish() 抛错并阻断 .devkit-ok",
                threwB && !new File(usrB, ".devkit-ok").exists() && !new File(usrB, DevkitCrossPkgRelocator.MARKER_V2).exists());
            check("B5 refusal 时保留 .devkit-pending 与 usr.old",
                pendB.isFile() && oldB.isDirectory());

            // 9C. verifyFreshRelocationCommitted 拦截 cancelled / null / 残留 .pending 标记
            DevkitCrossPkgRelocator.RelocateStats cancelledStats = new DevkitCrossPkgRelocator.RelocateStats();
            cancelledStats.cancelled = true;
            boolean threwCancel = false;
            try {
                DevkitCrossPkgRelocator.verifyFreshRelocationCommitted(usrA, pkg, cancelledStats);
            } catch (IOException ioe) {
                threwCancel = true;
            }
            check("B5 verifyFreshRelocationCommitted 拦截 cancelled=true", threwCancel);

            boolean threwNull = false;
            try {
                DevkitCrossPkgRelocator.verifyFreshRelocationCommitted(usrA, pkg, null);
            } catch (IOException ioe) {
                threwNull = true;
            }
            check("B5 verifyFreshRelocationCommitted 拦截 null stats", threwNull);

            // 9D. 干净跨包场景：Installer.finish() 落 .devkit-crosspkg-v2 与 .devkit-ok，并删除 .devkit-pending 与 usr.old
            File dataC = new File(tmp, "ok/data/user/0/" + pkg);
            File filesC = new File(dataC, "files");
            File usrC = new File(filesC, "usr");
            File homeC = new File(filesC, "home");
            File oldC = new File(filesC, "usr.old");
            new File(usrC, "bin").mkdirs();
            new File(usrC, "libexec/devkit/modules/cli").mkdirs();
            homeC.mkdirs();
            oldC.mkdirs();
            String shBin = new File("/system/bin/sh").exists() ? "/system/bin/sh" : "/bin/sh";
            File bashStub = new File(usrC, "bin/bash");
            Files.writeString(bashStub.toPath(), "#!" + shBin + "\nexit 0\n");
            bashStub.setExecutable(true, false);
            Files.writeString(new File(usrC, "libexec/devkit/first-run.sh").toPath(), "#!" + shBin + "\nexit 0\n");
            Files.writeString(new File(usrC, "libexec/devkit/modules/cli/first-run.sh").toPath(), "#!" + shBin + "\nexit 0\n");
            File pendC = new File(usrC, Installer.PENDING);
            Files.writeString(pendC.toPath(),
                "{\"base\":\"https://example.invalid/devkit-2026.12.20\",\"sha256\":\"" + "c".repeat(64) + "\",\"modules\":[\"cli\"]}\n");
            Files.writeString(new File(usrC, Installer.MODULES_JSON).toPath(),
                "{\"modules\":[{\"id\":\"cli\",\"kind\":\"module\",\"dir\":\"libexec/devkit/modules/cli\"}]}\n");

            invokeInstallerFinish(filesC, usrC, homeC, pkg);
            check("B5 干净跨包 Installer.finish() 落 .devkit-crosspkg-v2、.devkit-ok 与模块 .ok，并清理 .devkit-pending 与 usr.old",
                new File(usrC, DevkitCrossPkgRelocator.MARKER_V2).isFile()
                && new File(usrC, ".devkit-ok").isFile()
                && new File(usrC, "libexec/devkit/modules/cli/.ok").isFile()
                && !pendC.exists()
                && !oldC.exists());
        } finally {
            deleteTree(tmp);
        }
    }

    private static void invokeInstallerFinish(File filesDir, File usrDir, File homeDir, String pkg) throws Exception {
        Path stubTmp = Files.createTempDirectory("reloc-b5-stubs-");
        try {
            Path src = stubTmp.resolve("src");
            Path out = stubTmp.resolve("out");
            Files.createDirectories(out);
            Path jsonEx = src.resolve("org/json/JSONException.java");
            Path jsonArr = src.resolve("org/json/JSONArray.java");
            Path jsonObj = src.resolve("org/json/JSONObject.java");
            Path logJava = src.resolve("android/util/Log.java");
            Path osJava = src.resolve("android/system/Os.java");
            Path statJava = src.resolve("android/system/StructStat.java");
            Path errnoJava = src.resolve("android/system/ErrnoException.java");
            Files.createDirectories(jsonObj.getParent());
            Files.createDirectories(logJava.getParent());
            Files.createDirectories(osJava.getParent());
            Files.writeString(errnoJava,
                "package android.system;\n"
                + "public final class ErrnoException extends Exception {\n"
                + "  public final int errno;\n"
                + "  public ErrnoException(String fn, int errno) { super(fn + \" failed (errno=\" + errno + \")\"); this.errno = errno; }\n"
                + "}\n");
            Files.writeString(statJava,
                "package android.system;\n"
                + "public final class StructStat {\n"
                + "  public final int st_mode;\n"
                + "  public StructStat(int mode) { this.st_mode = mode; }\n"
                + "}\n");
            Files.writeString(osJava,
                "package android.system;\n"
                + "import java.nio.file.*;\n"
                + "public final class Os {\n"
                + "  public static StructStat lstat(String path) throws ErrnoException {\n"
                + "    Path p = Paths.get(path);\n"
                + "    if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) throw new ErrnoException(\"lstat\", 2);\n"
                + "    if (Files.isSymbolicLink(p)) return new StructStat(0120777);\n"
                + "    if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) return new StructStat(0040755);\n"
                + "    return new StructStat(0100644);\n"
                + "  }\n"
                + "  public static void chmod(String path, int mode) {}\n"
                + "  public static void rename(String from, String to) throws ErrnoException {\n"
                + "    try { Files.move(Paths.get(from), Paths.get(to), StandardCopyOption.REPLACE_EXISTING); }\n"
                + "    catch (Exception e) { throw new ErrnoException(\"rename\", 5); }\n"
                + "  }\n"
                + "  public static void symlink(String target, String link) throws ErrnoException {\n"
                + "    try { Files.createSymbolicLink(Paths.get(link), Paths.get(target)); }\n"
                + "    catch (Exception e) { throw new ErrnoException(\"symlink\", 5); }\n"
                + "  }\n"
                + "  public static void link(String existing, String link) throws ErrnoException {\n"
                + "    try { Files.createLink(Paths.get(link), Paths.get(existing)); }\n"
                + "    catch (Exception e) { throw new ErrnoException(\"link\", 5); }\n"
                + "  }\n"
                + "}\n");
            Files.writeString(logJava,
                "package android.util;\n"
                + "public final class Log {\n"
                + "  public static int i(String t, String m) { return 0; }\n"
                + "  public static int w(String t, String m) { return 0; }\n"
                + "  public static int e(String t, String m) { return 0; }\n"
                + "}\n");
            Files.writeString(jsonEx,
                "package org.json;\n"
                + "public class JSONException extends Exception { public JSONException(String m) { super(m); } }\n");
            Files.writeString(jsonArr,
                "package org.json;\n"
                + "import java.util.*;\n"
                + "public class JSONArray {\n"
                + "  private final List<Object> xs = new ArrayList<>();\n"
                + "  public JSONArray() {}\n"
                + "  public JSONArray(List<?> l) { if (l != null) xs.addAll(l); }\n"
                + "  public int length() { return xs.size(); }\n"
                + "  public String optString(int i) { Object v = i >= 0 && i < xs.size() ? xs.get(i) : null; return v == null ? \"\" : String.valueOf(v); }\n"
                + "  public JSONObject optJSONObject(int i) { Object v = i >= 0 && i < xs.size() ? xs.get(i) : null; return v instanceof JSONObject o ? o : null; }\n"
                + "  public String toString() { return xs.toString(); }\n"
                + "}\n");
            Files.writeString(jsonObj,
                "package org.json;\n"
                + "import java.util.*;\n"
                + "public class JSONObject {\n"
                + "  private final Map<String, Object> m = new LinkedHashMap<>();\n"
                + "  public JSONObject() {}\n"
                + "  @SuppressWarnings(\"unchecked\")\n"
                + "  public JSONObject(String s) throws JSONException {\n"
                + "    Object p = ha.chi.neo.ui.model.MiniJson.parse(s);\n"
                + "    if (p instanceof Map<?, ?> map) {\n"
                + "      for (Map.Entry<?, ?> e : map.entrySet()) {\n"
                + "        Object v = e.getValue();\n"
                + "        if (v instanceof List<?> l) {\n"
                + "          List<Object> conv = new ArrayList<>();\n"
                + "          for (Object x : l) conv.add(x instanceof Map<?, ?> xm ? wrapMap((Map<?, ?>) xm) : x);\n"
                + "          v = new JSONArray(conv);\n"
                + "        }\n"
                + "        m.put(String.valueOf(e.getKey()), v);\n"
                + "      }\n"
                + "    }\n"
                + "  }\n"
                + "  private static JSONObject wrapMap(Map<?, ?> map) {\n"
                + "    JSONObject o = new JSONObject();\n"
                + "    for (Map.Entry<?, ?> e : map.entrySet()) o.m.put(String.valueOf(e.getKey()), e.getValue());\n"
                + "    return o;\n"
                + "  }\n"
                + "  public JSONObject put(String k, long v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public JSONObject put(String k, Object v) throws JSONException { m.put(k, v); return this; }\n"
                + "  public String optString(String k) { return optString(k, \"\"); }\n"
                + "  public String optString(String k, String d) { Object v = m.get(k); return v == null ? d : String.valueOf(v); }\n"
                + "  public long optLong(String k) { Object v = m.get(k); return v instanceof Number n ? n.longValue() : 0L; }\n"
                + "  public JSONObject optJSONObject(String k) { Object v = m.get(k); return v instanceof JSONObject o ? o : null; }\n"
                + "  public JSONArray optJSONArray(String k) { Object v = m.get(k); return v instanceof JSONArray a ? a : null; }\n"
                + "  public String toString() { return ha.chi.neo.ui.model.JsonWriter.stringify(m); }\n"
                + "}\n");
            JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
            int rc = jc.run(null, null, null, "-cp", System.getProperty("java.class.path"), "-d", out.toString(),
                errnoJava.toString(), statJava.toString(), osJava.toString(),
                logJava.toString(), jsonEx.toString(), jsonArr.toString(), jsonObj.toString());
            if (rc != 0) throw new IllegalStateException("stub compile failed: " + rc);

            URL baseUrl = DevkitRelocatorTransactionTest.class.getProtectionDomain().getCodeSource().getLocation();
            try (URLClassLoader cl = new URLClassLoader(new URL[] { out.toUri().toURL(), baseUrl },
                    DevkitRelocatorTransactionTest.class.getClassLoader()) {
                @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null && ("android.util.Log".equals(name) || name.startsWith("android.system.")
                            || name.startsWith("org.json.") || name.startsWith("ha.chi.neo."))) {
                            try { c = findClass(name); } catch (ClassNotFoundException ignored) {}
                        }
                        if (c == null) return super.loadClass(name, resolve);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                }
            }) {
                Class<?> envCls = cl.loadClass("ha.chi.neo.Env");
                Class<?> instCls = cl.loadClass("ha.chi.neo.Installer");
                Field unsafeF = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
                unsafeF.setAccessible(true);
                Object unsafe = unsafeF.get(null);
                Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);

                Object env = alloc.invoke(unsafe, envCls);
                setAnyField(env, "files", filesDir);
                setAnyField(env, "usr", usrDir);
                setAnyField(env, "home", homeDir);
                setAnyField(env, "app", new File(filesDir, "app"));
                setAnyField(env, "log", new File(homeDir, "gateway.log"));
                setAnyField(env, "pkg", pkg);
                setAnyField(env, "nativeLib", filesDir.getPath());
                setAnyField(env, "appVersion", "1.0.0");
                setAnyField(env, "targetSdk", 36);
                setAnyField(env, "loader", false);

                Class<?> progCls = cl.loadClass("ha.chi.neo.Installer$Progress");
                Object prog = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[] { progCls }, (p, m, a) -> null);
                java.lang.reflect.Constructor<?> ctor = instCls.getDeclaredConstructor(envCls, progCls);
                ctor.setAccessible(true);
                Object ins = ctor.newInstance(env, prog);
                Method finishM = instCls.getDeclaredMethod("finish");
                finishM.setAccessible(true);
                try {
                    finishM.invoke(ins);
                } catch (InvocationTargetException ite) {
                    if (ite.getCause() instanceof IOException ioe) throw ioe;
                    if (ite.getCause() instanceof RuntimeException re) throw re;
                    if (ite.getCause() instanceof Error err) throw err;
                    throw new IOException(ite.getCause());
                }
            }
        } finally {
            deleteTree(stubTmp.toFile());
        }
    }

    private static void setAnyField(Object obj, String name, Object val) throws Exception {
        Field f = obj.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(obj, val);
    }

    // ── 工具函数 ──
    private static byte[] elfHead() {
        return new byte[] { 0x7f, 'E', 'L', 'F', 2, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static String sha256Of(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static int listSize(Object o) { return o instanceof List<?> l ? l.size() : 0; }

    private static byte[] buildTestZip(String[][] textEntries, String binName, byte[] binData) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (String[] row : textEntries) {
                byte[] bytes = row[1].getBytes(StandardCharsets.UTF_8);
                ZipEntry e = new ZipEntry(row[0]);
                if ("store".equals(row[2])) {
                    e.setMethod(ZipEntry.STORED);
                    e.setSize(bytes.length);
                    e.setCompressedSize(bytes.length);
                    CRC32 crc = new CRC32();
                    crc.update(bytes);
                    e.setCrc(crc.getValue());
                }
                zos.putNextEntry(e);
                zos.write(bytes);
                zos.closeEntry();
            }
            if (binName != null && binData != null) {
                ZipEntry e = new ZipEntry(binName);
                zos.putNextEntry(e);
                zos.write(binData);
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static boolean findFileContainingBytes(File dir, byte[] expected) throws IOException {
        if (dir == null || !dir.isDirectory()) return false;
        File[] kids = dir.listFiles();
        if (kids == null) return false;
        for (File k : kids) {
            if (k.isDirectory()) {
                if (findFileContainingBytes(k, expected)) return true;
            } else if (k.isFile() && Arrays.equals(expected, Files.readAllBytes(k.toPath()))) {
                return true;
            }
        }
        return false;
    }

    private static void testPythonStdlibRelocationPycacheCleanupAndDataUser0Alias() throws Exception {
        File tmp = Files.createTempDirectory("reloc-py-alias-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmp, "data/user/0/" + pkg);
            File filesDir = new File(dataDir, "files");
            File usrDir = new File(filesDir, "usr");
            File homeDir = new File(filesDir, "home");
            new File(usrDir, "lib/python3.14/__pycache__").mkdirs();
            new File(usrDir, "lib/python3.14/config-3.14").mkdirs();
            new File(usrDir, "lib/python3.14/site-packages/pip/_vendor").mkdirs();
            new File(usrDir, "libexec/devkit").mkdirs();
            homeDir.mkdirs();

            String subSrc = "SHELL = '/data/data/ha.chi.neo/files/usr/bin/sh'\n";
            String cfgJson = "{\"prefix\":\"/data/data/ha.chi.neo/files/usr\"}\n";
            String mkSrc = "PREFIX=/data/data/ha.chi.neo/files/usr\n";
            String pipSrc = "CA='/data/data/ha.chi.neo/files/usr/etc/tls/cert.pem'\n";
            File subPy = new File(usrDir, "lib/python3.14/subprocess.py");
            File jsonFile = new File(usrDir, "lib/python3.14/_sysconfig_vars__android.json");
            File mkFile = new File(usrDir, "lib/python3.14/config-3.14/Makefile");
            File pipPy = new File(usrDir, "lib/python3.14/site-packages/pip/_vendor/certs.py");
            File stalePyc = new File(usrDir, "lib/python3.14/__pycache__/subprocess.cpython-314.pyc");
            File cleanPy = new File(usrDir, "lib/python3.14/cleanmod.py");
            File cleanPyc = new File(usrDir, "lib/python3.14/__pycache__/cleanmod.cpython-314.pyc");
            Files.writeString(subPy.toPath(), subSrc);
            Files.writeString(jsonFile.toPath(), cfgJson);
            Files.writeString(mkFile.toPath(), mkSrc);
            Files.writeString(pipPy.toPath(), pipSrc);
            Files.write(stalePyc.toPath(), concat(new byte[] { 0, 1, 2, 3 }, ascii("/data/data/ha.chi.neo/files/usr/bin/sh\0")));
            Files.writeString(cleanPy.toPath(), "X = 1\n");
            Files.write(cleanPyc.toPath(), concat(new byte[] { 0, 1, 2, 3 }, ascii("clean_bytecode")));

            // 1) 完整迁移：重定位 Python stdlib 文本 + 清除陈旧异包 __pycache__/*.pyc + 保留干净 .pyc
            String man = sha256Of(subSrc.getBytes(StandardCharsets.UTF_8)) + " " + subSrc.length() + " lib/python3.14/subprocess.py\n"
                + sha256Of(cfgJson.getBytes(StandardCharsets.UTF_8)) + " " + cfgJson.length() + " lib/python3.14/_sysconfig_vars__android.json\n"
                + sha256Of(mkSrc.getBytes(StandardCharsets.UTF_8)) + " " + mkSrc.length() + " lib/python3.14/config-3.14/Makefile\n"
                + sha256Of(pipSrc.getBytes(StandardCharsets.UTF_8)) + " " + pipSrc.length() + " lib/python3.14/site-packages/pip/_vendor/certs.py\n";
            Files.writeString(new File(usrDir, "libexec/devkit/MANIFEST").toPath(), man);

            boolean migrated = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, pkg);
            check("Python stdlib 全量文本重定位与事务提交成功",
                migrated
                && ("SHELL = '" + usrDir.getPath() + "/bin/sh'\n").equals(Files.readString(subPy.toPath()))
                && ("{\"prefix\":\"" + usrDir.getPath() + "\"}\n").equals(Files.readString(jsonFile.toPath()))
                && ("PREFIX=" + usrDir.getPath() + "\n").equals(Files.readString(mkFile.toPath()))
                && ("CA='" + usrDir.getPath() + "/etc/tls/cert.pem'\n").equals(Files.readString(pipPy.toPath())));
            check("含异包路径的陈旧 __pycache__/*.pyc 被清除且干净 .pyc 保留",
                !stalePyc.exists() && cleanPyc.isFile());

            // 2) 既有 rev=3 安装升级到 ALGORITHM_REV=4：MARKER_V2 命中快路径时仍能定向补齐 Python stdlib 与陈旧 .pyc
            File dataDir2 = new File(tmp, "rev3/data/user/0/" + pkg);
            File usrDir2 = new File(dataDir2, "files/usr");
            File homeDir2 = new File(dataDir2, "files/home");
            new File(usrDir2, "lib/python3.14/__pycache__").mkdirs();
            new File(usrDir2, "libexec/devkit").mkdirs();
            homeDir2.mkdirs();
            File subPy2 = new File(usrDir2, "lib/python3.14/subprocess.py");
            File stalePyc2 = new File(usrDir2, "lib/python3.14/__pycache__/subprocess.cpython-314.pyc");
            Files.writeString(subPy2.toPath(), subSrc);
            Files.write(stalePyc2.toPath(), concat(new byte[] { 0, 1, 2, 3 }, ascii("/data/data/ha.chi.neo/files/usr/bin/sh\0")));
            Files.writeString(new File(usrDir2, "libexec/devkit/MANIFEST").toPath(),
                sha256Of(subSrc.getBytes(StandardCharsets.UTF_8)) + " " + subSrc.length() + " lib/python3.14/subprocess.py\n");
            Files.writeString(new File(usrDir2, DevkitCrossPkgRelocator.MARKER_V2).toPath(), pkg + "\n");
            Files.writeString(new File(usrDir2, DevkitCrossPkgRelocator.TX_STATE_FILE).toPath(),
                "{\"phase\":\"committed\",\"algorithmRev\":3,\"entries\":[{\"rel\":\"bin/old\",\"beforeDigest\":\"a 1\",\"afterDigest\":\"b 1\"}]}\n");

            boolean fastRet = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir2, usrDir2, homeDir2, pkg);
            Map<String, Object> healedTx = DevkitCrossPkgRelocator.readTransactionState(usrDir2);
            check("既有 rev=3 命中 MARKER_V2 时自动补齐 Python stdlib、删陈旧 pyc 并保留旧 entries 升至 rev=4",
                !fastRet
                && Files.readString(subPy2.toPath()).contains(usrDir2.getPath() + "/bin/sh")
                && !stalePyc2.exists()
                && healedTx != null
                && ((Number) healedTx.get("algorithmRev")).intValue() == DevkitCrossPkgRelocator.ALGORITHM_REV
                && "committed".equals(healedTx.get("phase"))
                && listSize(healedTx.get("entries")) >= 2);

            // 2b) rev=3 补齐中途被取消：绝不提前升至 rev=4
            File dataDirCancel = new File(tmp, "rev3-cancel/data/user/0/" + pkg);
            File usrDirCancel = new File(dataDirCancel, "files/usr");
            File homeDirCancel = new File(dataDirCancel, "files/home");
            new File(usrDirCancel, "lib/python3.14").mkdirs();
            homeDirCancel.mkdirs();
            Files.writeString(new File(usrDirCancel, "lib/python3.14/subprocess.py").toPath(), subSrc);
            Files.writeString(new File(usrDirCancel, DevkitCrossPkgRelocator.MARKER_V2).toPath(), pkg + "\n");
            Files.writeString(new File(usrDirCancel, DevkitCrossPkgRelocator.TX_STATE_FILE).toPath(),
                "{\"phase\":\"committed\",\"algorithmRev\":3,\"entries\":[]}\n");
            int[] cancelCalls = { 0 };
            DevkitCrossPkgRelocator.migrateExistingInstall(dataDirCancel, usrDirCancel, homeDirCancel, pkg, null, () -> ++cancelCalls[0] >= 3);
            Map<String, Object> cancelTx = DevkitCrossPkgRelocator.readTransactionState(usrDirCancel);
            check("rev=3 补齐在 healPythonStdlibIfNeeded 中途被取消时不得把 algorithmRev 升至 4",
                cancelCalls[0] >= 3 && cancelTx != null && ((Number) cancelTx.get("algorithmRev")).intValue() == 3);

            // 2c) rev=3 补齐遇到用户改写 .py 导致基线摘要冲突：必须在 tx.conflicts 暴露冲突且不得推进 algorithmRev，后续重启不得静默跳过
            File dataDirConf = new File(tmp, "rev3-conflict/data/user/0/" + pkg);
            File usrDirConf = new File(dataDirConf, "files/usr");
            File homeDirConf = new File(dataDirConf, "files/home");
            new File(usrDirConf, "lib/python3.14").mkdirs();
            new File(usrDirConf, "libexec/devkit").mkdirs();
            homeDirConf.mkdirs();
            Files.writeString(new File(usrDirConf, "lib/python3.14/subprocess.py").toPath(), subSrc + "# user-edited\n");
            Files.writeString(new File(usrDirConf, "libexec/devkit/MANIFEST").toPath(),
                sha256Of(subSrc.getBytes(StandardCharsets.UTF_8)) + " " + subSrc.length() + " lib/python3.14/subprocess.py\n");
            Files.writeString(new File(usrDirConf, DevkitCrossPkgRelocator.MARKER_V2).toPath(), pkg + "\n");
            Files.writeString(new File(usrDirConf, DevkitCrossPkgRelocator.TX_STATE_FILE).toPath(),
                "{\"phase\":\"committed\",\"algorithmRev\":3,\"entries\":[]}\n");
            DevkitCrossPkgRelocator.migrateExistingInstall(dataDirConf, usrDirConf, homeDirConf, pkg);
            Map<String, Object> confTx = DevkitCrossPkgRelocator.readTransactionState(usrDirConf);
            check("rev=3 补齐遇到基线冲突时记录 conflicts、phase=failed 且 algorithmRev 保持 3 不升至 4",
                confTx != null
                && "failed".equals(confTx.get("phase"))
                && listSize(confTx.get("conflicts")) >= 1
                && ((Number) confTx.get("algorithmRev")).intValue() == 3
                && new File(usrDirConf, DevkitCrossPkgRelocator.MARKER_V2_PENDING).isFile());
            DevkitCrossPkgRelocator.migrateExistingInstall(dataDirConf, usrDirConf, homeDirConf, pkg);
            Map<String, Object> confTx2 = DevkitCrossPkgRelocator.readTransactionState(usrDirConf);
            check("冲突未解决时后续启动不会静默跳过，仍保持 failed 与 algorithmRev=3",
                confTx2 != null
                && "failed".equals(confTx2.get("phase"))
                && listSize(confTx2.get("conflicts")) >= 1
                && ((Number) confTx2.get("algorithmRev")).intValue() == 3);

            // 2c2) rev=3 补齐在已原地改写首个 .py 后中断：改写前已落 pending/healing，下次恢复经 scanFallback 逆向复验并重算两份 MANIFEST
            File dataDirMid = new File(tmp, "rev3-mid-heal/data/user/0/" + pkg);
            File usrDirMid = new File(dataDirMid, "files/usr");
            File homeDirMid = new File(dataDirMid, "files/home");
            new File(usrDirMid, "lib/python3.14").mkdirs();
            new File(usrDirMid, "libexec/devkit").mkdirs();
            homeDirMid.mkdirs();
            String alphaSrc = "A_SH = '/data/data/ha.chi.neo/files/usr/bin/sh'\n";
            String betaSrc = "B_SH = '/data/data/ha.chi.neo/files/usr/bin/sh'\n";
            File alphaPy = new File(usrDirMid, "lib/python3.14/alpha.py");
            File betaPy = new File(usrDirMid, "lib/python3.14/beta.py");
            Files.writeString(alphaPy.toPath(), alphaSrc);
            Files.writeString(betaPy.toPath(), betaSrc);
            String midManifest = sha256Of(alphaSrc.getBytes(StandardCharsets.UTF_8)) + " " + alphaSrc.length() + " lib/python3.14/alpha.py\n"
                + sha256Of(betaSrc.getBytes(StandardCharsets.UTF_8)) + " " + betaSrc.length() + " lib/python3.14/beta.py\n";
            Files.writeString(new File(usrDirMid, "libexec/devkit/MANIFEST").toPath(), midManifest);
            Files.writeString(new File(usrDirMid, DevkitCrossPkgRelocator.MARKER_V2).toPath(), pkg + "\n");
            Files.writeString(new File(usrDirMid, DevkitCrossPkgRelocator.TX_STATE_FILE).toPath(),
                "{\"phase\":\"committed\",\"algorithmRev\":3,\"entries\":[]}\n");
            boolean[] sawMutated = { false };
            DevkitCrossPkgRelocator.migrateExistingInstall(dataDirMid, usrDirMid, homeDirMid, pkg, null, () -> {
                try {
                    boolean aDone = Files.readString(alphaPy.toPath()).contains(usrDirMid.getPath());
                    boolean bDone = Files.readString(betaPy.toPath()).contains(usrDirMid.getPath());
                    if (aDone || bDone) { sawMutated[0] = true; return true; }
                } catch (IOException ignored) { /* 读取文件状态失败按未取消处理 */ }
                return false;
            });
            Map<String, Object> midTx = DevkitCrossPkgRelocator.readTransactionState(usrDirMid);
            check("rev=3 补齐改写首个 .py 前已落 pending 与 healing(rev=3)，中途取消后保留现场",
                sawMutated[0]
                && new File(usrDirMid, DevkitCrossPkgRelocator.MARKER_V2_PENDING).isFile()
                && midTx != null
                && "healing".equals(midTx.get("phase"))
                && ((Number) midTx.get("algorithmRev")).intValue() == 3
                && !new File(usrDirMid, ".devkit-manifest").exists());
            DevkitCrossPkgRelocator.migrateExistingInstall(dataDirMid, usrDirMid, homeDirMid, pkg);
            Map<String, Object> recTx = DevkitCrossPkgRelocator.readTransactionState(usrDirMid);
            String recManifest = Files.readString(new File(usrDirMid, ".devkit-manifest").toPath());
            byte[] alphaAfter = Files.readAllBytes(alphaPy.toPath());
            byte[] betaAfter = Files.readAllBytes(betaPy.toPath());
            check("中途中断后的二次恢复对已改写与未改写 .py 全部逆向复验并重算 .devkit-manifest，清理 pending 升至 rev=4",
                new String(alphaAfter, StandardCharsets.UTF_8).contains(usrDirMid.getPath() + "/bin/sh")
                && new String(betaAfter, StandardCharsets.UTF_8).contains(usrDirMid.getPath() + "/bin/sh")
                && recManifest.contains(sha256Of(alphaAfter) + " " + alphaAfter.length + " lib/python3.14/alpha.py")
                && recManifest.contains(sha256Of(betaAfter) + " " + betaAfter.length + " lib/python3.14/beta.py")
                && !new File(usrDirMid, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists()
                && recTx != null
                && "committed".equals(recTx.get("phase"))
                && ((Number) recTx.get("algorithmRev")).intValue() == DevkitCrossPkgRelocator.ALGORITHM_REV);

            // 2c3) __pycache__ 软链与子项软链安全：invalidatePythonPycacheFor 绝不跟随软链删除目录外文件
            File symRoot = new File(tmp, "pycache-symlink-safety");
            File victimDir = new File(symRoot, "outside-victim");
            File pyPkgDir = new File(symRoot, "lib/python3.14");
            victimDir.mkdirs();
            pyPkgDir.mkdirs();
            File victimPyc = new File(victimDir, "mod.cpython-314.pyc");
            File victimSib = new File(victimDir, "sib-target.pyc");
            File victimChild = new File(victimDir, "child-target.pyc");
            Files.writeString(victimPyc.toPath(), "KEEP_VICTIM_DIR_PYC");
            Files.writeString(victimSib.toPath(), "KEEP_VICTIM_SIB");
            Files.writeString(victimChild.toPath(), "KEEP_VICTIM_CHILD");
            File symPy = new File(pyPkgDir, "mod.py");
            Files.writeString(symPy.toPath(), "X = 1\n");
            Files.createSymbolicLink(new File(pyPkgDir, "__pycache__").toPath(), victimDir.toPath());
            Files.createSymbolicLink(new File(pyPkgDir, "mod.pyc").toPath(), victimSib.toPath());
            DevkitRelocArchive.invalidatePythonPycacheFor(symPy);
            check("__pycache__ 为指向外部目录的软链时绝不跟随删除外部 .pyc 与同级软链目标",
                victimPyc.isFile() && victimSib.isFile() && Files.isSymbolicLink(new File(pyPkgDir, "mod.pyc").toPath()));
            // 真实 __pycache__ 目录内混合软链子项与常规 .pyc：只删常规 .pyc，不动软链目标
            Files.delete(new File(pyPkgDir, "__pycache__").toPath());
            File realPc = new File(pyPkgDir, "__pycache__");
            realPc.mkdirs();
            File realPyc = new File(realPc, "mod.cpython-314.pyc");
            Files.writeString(realPyc.toPath(), "DELETE_ME");
            Files.createSymbolicLink(new File(realPc, "mod.cpython-314.opt-1.pyc").toPath(), victimChild.toPath());
            DevkitRelocArchive.invalidatePythonPycacheFor(symPy);
            check("真实 __pycache__ 仅删除常规 .pyc，跳过子软链且不伤及外部目标",
                !realPyc.exists() && victimChild.isFile() && Files.isSymbolicLink(new File(realPc, "mod.cpython-314.opt-1.pyc").toPath()));

            // 2d) 无 tx 文件的早期 MARKER_V2 安装在干净扫描后写入 rev=4，避免每次冷启重复遍历 lib/python*
            File dataDirLegacy = new File(tmp, "legacy-marker/data/user/0/" + pkg);
            File usrDirLegacy = new File(dataDirLegacy, "files/usr");
            File homeDirLegacy = new File(dataDirLegacy, "files/home");
            new File(usrDirLegacy, "lib/python3.14").mkdirs();
            homeDirLegacy.mkdirs();
            Files.writeString(new File(usrDirLegacy, "lib/python3.14/clean.py").toPath(), "X = 1\n");
            Files.writeString(new File(usrDirLegacy, DevkitCrossPkgRelocator.MARKER_V2).toPath(), pkg + "\n");
            DevkitCrossPkgRelocator.migrateExistingInstall(dataDirLegacy, usrDirLegacy, homeDirLegacy, pkg);
            Map<String, Object> legTx = DevkitCrossPkgRelocator.readTransactionState(usrDirLegacy);
            check("无 tx 的早期 MARKER_V2 干净补齐后写入 committed + rev=4",
                legTx != null
                && "committed".equals(legTx.get("phase"))
                && ((Number) legTx.get("algorithmRev")).intValue() == DevkitCrossPkgRelocator.ALGORITHM_REV);

            // 3) flavor=36 /data/user/0 <-> /data/data 路径别名归属与冒号去重一致 + TERMUX_APP__DATA_DIR 异包清洗
            File fakeUsr = new File("/data/user/0/" + pkg + "/files/usr");
            check("/data/data/<ownPkg> 与 /data/user/0/<ownPkg> 归属一致",
                DevkitCrossPkgEnv.classifyOwner("/data/data/" + pkg + "/files/usr/bin/bash", fakeUsr, pkg) == DevkitCrossPkgEnv.EnvOwner.APP_MANAGED
                && DevkitCrossPkgEnv.classifyOwner("/data/user/0/" + pkg + "/files/home/x", fakeUsr, pkg) == DevkitCrossPkgEnv.EnvOwner.USER_EXPLICIT
                && DevkitCrossPkgEnv.classifyOwner("/data/data/" + pkg + "/files/home/x", fakeUsr, pkg) == DevkitCrossPkgEnv.EnvOwner.USER_EXPLICIT);

            Map<String, String> aliasEnv = new LinkedHashMap<>();
            aliasEnv.put("PATH", "/data/user/0/" + pkg + "/files/usr/bin:/data/data/" + pkg + "/files/usr/bin:/system/bin");
            aliasEnv.put("TERMUX_APP__DATA_DIR", "/data/data/ha.chi.neo");
            aliasEnv.put("TERMUX_APP__LEGACY_DATA_DIR", "/data/user/0/ha.chi.neo");
            DevkitCrossPkgEnv.EnvReport aliasRep = DevkitCrossPkgEnv.applyWithReport(aliasEnv, usrDir, pkg, "ha.chi.neo");
            check("PATH 对 /data/user/0 与 /data/data 同包别名去重，且清洗异包 TERMUX_APP__DATA_DIR 与 LEGACY_DATA_DIR",
                Arrays.asList(aliasEnv.get("PATH").split(":")).equals(
                    Arrays.asList("/data/user/0/" + pkg + "/files/usr/bin", "/system/bin"))
                && dataDir.getPath().equals(aliasEnv.get("TERMUX_APP__DATA_DIR"))
                && ("/data/data/" + pkg).equals(aliasEnv.get("TERMUX_APP__LEGACY_DATA_DIR"))
                && aliasRep.hasDiagnostic("TERMUX_APP__DATA_DIR", "replaced_foreign_pkg")
                && aliasRep.hasDiagnostic("TERMUX_APP__LEGACY_DATA_DIR", "replaced_foreign_pkg"));

            // 3b) flavor=36 冷启未设 TERMUX_APP__DATA_DIR / LEGACY_DATA_DIR 时主动补齐双别名且幂等无误报
            Map<String, String> freshEnv = new LinkedHashMap<>();
            DevkitCrossPkgEnv.EnvReport freshRep1 = DevkitCrossPkgEnv.applyWithReport(freshEnv, usrDir, pkg, "ha.chi.neo");
            DevkitCrossPkgEnv.EnvReport freshRep2 = DevkitCrossPkgEnv.applyWithReport(freshEnv, usrDir, pkg, "ha.chi.neo");
            check("未设 TERMUX_APP__DATA_DIR/LEGACY_DATA_DIR 时自动补齐 dataParent 与 /data/data/<ownPkg> 且二次调用无误报",
                dataDir.getPath().equals(freshEnv.get("TERMUX_APP__DATA_DIR"))
                && ("/data/data/" + pkg).equals(freshEnv.get("TERMUX_APP__LEGACY_DATA_DIR"))
                && freshRep1.ownership.get("TERMUX_APP__DATA_DIR") == DevkitCrossPkgEnv.EnvOwner.APP_MANAGED
                && freshRep1.ownership.get("TERMUX_APP__LEGACY_DATA_DIR") == DevkitCrossPkgEnv.EnvOwner.APP_MANAGED
                && freshRep2.ownership.get("TERMUX_APP__DATA_DIR") == DevkitCrossPkgEnv.EnvOwner.APP_MANAGED
                && !freshRep2.hasDiagnostic("TERMUX_APP__LEGACY_DATA_DIR", "invalid_explicit_path"));

            // 3c) 陈旧同包重复/错位 DATA_DIR 与 LEGACY_DATA_DIR 均双向归一化，非法包名回退 dataParent
            Map<String, String> dupLegacyEnv = new LinkedHashMap<>();
            dupLegacyEnv.put("TERMUX_APP__DATA_DIR", "/data/data/" + pkg);
            dupLegacyEnv.put("TERMUX_APP__LEGACY_DATA_DIR", dataDir.getPath());
            DevkitCrossPkgEnv.EnvReport dupRep = DevkitCrossPkgEnv.applyWithReport(dupLegacyEnv, usrDir, pkg, "ha.chi.neo");
            check("陈旧同包错位 TERMUX_APP__DATA_DIR 与 LEGACY_DATA_DIR 双向归一化且无误报",
                dataDir.getPath().equals(dupLegacyEnv.get("TERMUX_APP__DATA_DIR"))
                && ("/data/data/" + pkg).equals(dupLegacyEnv.get("TERMUX_APP__LEGACY_DATA_DIR"))
                && !dupRep.hasDiagnostic("TERMUX_APP__DATA_DIR", "invalid_explicit_path")
                && !dupRep.hasDiagnostic("TERMUX_APP__LEGACY_DATA_DIR", "invalid_explicit_path"));

            Map<String, String> subDataEnv = new LinkedHashMap<>();
            subDataEnv.put("TERMUX_APP__DATA_DIR", filesDir.getPath());
            DevkitCrossPkgEnv.applyWithReport(subDataEnv, usrDir, pkg, "ha.chi.neo");
            check("子目录形式的 APP_MANAGED TERMUX_APP__DATA_DIR 归一化为 dataParent",
                dataDir.getPath().equals(subDataEnv.get("TERMUX_APP__DATA_DIR")));

            File nestedSandboxUsr = new File(homeDir, ".cache/sandbox-1/usr");
            nestedSandboxUsr.mkdirs();
            Map<String, String> nestedSandboxEnv = new LinkedHashMap<>();
            nestedSandboxEnv.put("TERMUX_APP__DATA_DIR", dataDir.getPath());
            nestedSandboxEnv.put("TERMUX_APP__LEGACY_DATA_DIR", "/data/data/" + pkg);
            DevkitCrossPkgEnv.applyWithReport(nestedSandboxEnv, nestedSandboxUsr, pkg, "ha.chi.neo");
            check("非 /files/usr 嵌套沙盒前缀绝不把 TERMUX_APP__DATA_DIR 改写为 .cache 父目录",
                dataDir.getPath().equals(nestedSandboxEnv.get("TERMUX_APP__DATA_DIR"))
                && ("/data/data/" + pkg).equals(nestedSandboxEnv.get("TERMUX_APP__LEGACY_DATA_DIR")));

            File anonDataDir = new File(tmp, "anon-data");
            File anonUsrDir = new File(anonDataDir, "files/usr");
            anonUsrDir.mkdirs();
            Map<String, String> anonEnv = new LinkedHashMap<>();
            DevkitCrossPkgEnv.applyWithReport(anonEnv, anonUsrDir, "../bad", "ha.chi.neo");
            check("无效包名时 TERMUX_APP__LEGACY_DATA_DIR 回退为 dataParent，且 isValidAndroidPkg 边界正确",
                anonDataDir.getPath().equals(anonEnv.get("TERMUX_APP__DATA_DIR"))
                && anonDataDir.getPath().equals(anonEnv.get("TERMUX_APP__LEGACY_DATA_DIR"))
                && DevkitCrossPkgEnv.isValidAndroidPkg(pkg)
                && !DevkitCrossPkgEnv.isValidAndroidPkg("")
                && !DevkitCrossPkgEnv.isValidAndroidPkg("tmp")
                && !DevkitCrossPkgEnv.isValidAndroidPkg("../bad"));

            // 3d) Env.applyTermuxDataDirs 与 DevkitCrossPkgEnv 双别名语义一致（含 /data/data/<pkg> 入口配对补齐 /data/user/0/<pkg>）
            Map<String, String> envHelper = new LinkedHashMap<>();
            Env.applyTermuxDataDirs(envHelper, new File(dataDir, "files"), pkg);
            Map<String, String> envHelperLegacyRoot = new LinkedHashMap<>();
            Env.applyTermuxDataDirs(envHelperLegacyRoot, new File("/data/data/" + pkg + "/files"), pkg);
            Map<String, String> envHelperBadPkg = new LinkedHashMap<>();
            Env.applyTermuxDataDirs(envHelperBadPkg, new File(dataDir, "files"), "../evil");
            check("Env.applyTermuxDataDirs 写入双别名、/data/data 入口补配 /data/user/0、非法包名回退 dataDir",
                dataDir.getPath().equals(envHelper.get("TERMUX_APP__DATA_DIR"))
                && ("/data/data/" + pkg).equals(envHelper.get("TERMUX_APP__LEGACY_DATA_DIR"))
                && ("/data/user/0/" + pkg).equals(envHelperLegacyRoot.get("TERMUX_APP__DATA_DIR"))
                && ("/data/data/" + pkg).equals(envHelperLegacyRoot.get("TERMUX_APP__LEGACY_DATA_DIR"))
                && dataDir.getPath().equals(envHelperBadPkg.get("TERMUX_APP__DATA_DIR"))
                && dataDir.getPath().equals(envHelperBadPkg.get("TERMUX_APP__LEGACY_DATA_DIR")));
        } finally {
            deleteTree(tmp);
        }
    }

    // ── 11. R2 P1-03 / P1-04: healPythonStdlib 仅限定 lib/python、清残留 .reloc-tmp-*、rebase 前落盘 healing 检查点与 JMOD 临时文件安全 ──
    private static void testHealPythonScopingTempSweepCheckpointAndJmodTempSafety() throws Exception {
        File tmp = Files.createTempDirectory("reloc-r2-p1-").toFile();
        try {
            String pkg = "ha.chi.codnexture";

            // 11A. Rev-3 -> rev-4：非 Python 清单文件（etc/profile、bin/helper）已被用户/postinst 改写且含 targetUsr，
            //      且 lib/python3.14 下存在残留 .reloc-tmp-* 文件：heal 必须顺利升至 rev-4、扫掉残留 tmp、不误报 baseline_mismatch！
            File dA = new File(tmp, "rev3-nonpy-edited/data/user/0/" + pkg);
            File uA = new File(dA, "files/usr"), hA = new File(dA, "files/home");
            new File(uA, "lib/python3.14/site-packages").mkdirs();
            new File(uA, "etc").mkdirs();
            new File(uA, "bin").mkdirs();
            new File(uA, "libexec/devkit").mkdirs();
            hA.mkdirs();

            String origProfile = "export PREFIX=/data/data/ha.chi.neo/files/usr\n";
            String origHelper = "#!/data/data/ha.chi.neo/files/usr/bin/sh\necho orig\n";
            String origSubPy = "SH = '/data/data/ha.chi.neo/files/usr/bin/sh'\n";
            // 用户/postinst 改写后的非 Python 文件包含本包 targetUsr，既不等于原始摘要也无法逆向还原为原始摘要
            String userProfile = "export PREFIX=" + uA.getPath() + "\n# user-custom-postinst\n";
            String userHelper = "#!" + uA.getPath() + "/bin/sh\necho user-edited\n";
            Files.writeString(new File(uA, "etc/profile").toPath(), userProfile);
            Files.writeString(new File(uA, "bin/helper").toPath(), userHelper);
            File subPyA = new File(uA, "lib/python3.14/subprocess.py");
            Files.writeString(subPyA.toPath(), origSubPy);
            File staleTmpTop = new File(uA, "lib/python3.14/.reloc-tmp-subprocess.py-999");
            File staleTmpNested = new File(uA, "lib/python3.14/site-packages/.reloc-tmp-pkg.py-888");
            Files.writeString(staleTmpTop.toPath(), "LEFTOVER_TMP_1");
            Files.writeString(staleTmpNested.toPath(), "LEFTOVER_TMP_2");

            String origManA = sha256Of(origProfile.getBytes(StandardCharsets.UTF_8)) + " " + origProfile.length() + " etc/profile\n"
                + sha256Of(origHelper.getBytes(StandardCharsets.UTF_8)) + " " + origHelper.length() + " bin/helper\n"
                + sha256Of(origSubPy.getBytes(StandardCharsets.UTF_8)) + " " + origSubPy.length() + " lib/python3.14/subprocess.py\n";
            Files.writeString(new File(uA, "libexec/devkit/MANIFEST").toPath(), origManA);
            Files.writeString(new File(uA, DevkitCrossPkgRelocator.MARKER_V2).toPath(), pkg + "\n");
            Files.writeString(new File(uA, DevkitCrossPkgRelocator.TX_STATE_FILE).toPath(),
                "{\"phase\":\"committed\",\"algorithmRev\":3,\"entries\":[]}\n");

            DevkitCrossPkgRelocator.migrateExistingInstall(dA, uA, hA, pkg);
            Map<String, Object> txA = DevkitCrossPkgRelocator.readTransactionState(uA);
            byte[] subAfterA = Files.readAllBytes(subPyA.toPath());
            String localManA = Files.readString(new File(uA, ".devkit-manifest").toPath());
            check("Rev-3 -> rev-4 heal 遇到被用户/postinst 改写且含 targetUsr 的 etc/profile 与 bin/helper 不误报冲突并成功提交 rev=4",
                txA != null
                && "committed".equals(txA.get("phase"))
                && ((Number) txA.get("algorithmRev")).intValue() == DevkitCrossPkgRelocator.ALGORITHM_REV
                && listSize(txA.get("conflicts")) == 0
                && !new File(uA, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists()
                && new String(subAfterA, StandardCharsets.UTF_8).contains(uA.getPath() + "/bin/sh")
                && localManA.contains(sha256Of(subAfterA) + " " + subAfterA.length + " lib/python3.14/subprocess.py"));
            check("healPythonStdlibIfNeeded 清理 lib/python* 顶层与子目录残留 .reloc-tmp-* 文件",
                !staleTmpTop.exists() && !staleTmpNested.exists());

            // 11B. 中断恢复（phase=healing + pending 存在，scanFallback=true）叠加被改写的非 Python 文件 + rebase 前 healing 检查点保留 provenance
            File dB = new File(tmp, "rev3-heal-checkpoint/data/user/0/" + pkg);
            File uB = new File(dB, "files/usr"), hB = new File(dB, "files/home");
            new File(uB, "lib/python3.14").mkdirs();
            new File(uB, "etc").mkdirs();
            new File(uB, "libexec/devkit").mkdirs();
            hB.mkdirs();
            String userProfileB = "export PREFIX=" + uB.getPath() + "\n# custom-edit-B\n";
            Files.writeString(new File(uB, "etc/profile").toPath(), userProfileB);
            File subPyB = new File(uB, "lib/python3.14/subprocess.py");
            Files.writeString(subPyB.toPath(), origSubPy);
            String origManB = sha256Of(origProfile.getBytes(StandardCharsets.UTF_8)) + " " + origProfile.length() + " etc/profile\n"
                + sha256Of(origSubPy.getBytes(StandardCharsets.UTF_8)) + " " + origSubPy.length() + " lib/python3.14/subprocess.py\n";
            Files.writeString(new File(uB, "libexec/devkit/MANIFEST").toPath(), origManB);
            Files.writeString(new File(uB, DevkitCrossPkgRelocator.MARKER_V2).toPath(), pkg + "\n");
            Files.writeString(new File(uB, DevkitCrossPkgRelocator.TX_STATE_FILE).toPath(),
                "{\"phase\":\"committed\",\"algorithmRev\":3,\"entries\":[{\"rel\":\"bin/old\",\"beforeDigest\":\"a 1\",\"afterDigest\":\"b 1\"}]}\n");

            // 当 pre-rebase healing 检查点写入新 subprocess.py provenance 后、rebaseAllManifests 入口处触发取消
            boolean[] sawCheckpoint = { false };
            DevkitCrossPkgRelocator.migrateExistingInstall(dB, uB, hB, pkg, null, () -> {
                Map<String, Object> curTx = DevkitCrossPkgRelocator.readTransactionState(uB);
                if (curTx != null && "healing".equals(curTx.get("phase")) && listSize(curTx.get("entries")) >= 2) {
                    sawCheckpoint[0] = true;
                    return true;
                }
                return false;
            });
            Map<String, Object> midTxB = DevkitCrossPkgRelocator.readTransactionState(uB);
            check("rebaseAllManifests 前已落盘含 prevEntries+stats.entries 的 healing 检查点，中断后保留 provenance",
                sawCheckpoint[0]
                && midTxB != null
                && "healing".equals(midTxB.get("phase"))
                && ((Number) midTxB.get("algorithmRev")).intValue() == 3
                && listSize(midTxB.get("entries")) >= 2
                && !new File(uB, ".devkit-manifest").exists());

            // 二次启动恢复：scanFallback=true 仅限定 lib/python*，借助 provenance 重算 MANIFEST 且忽略被改写的 etc/profile
            DevkitCrossPkgRelocator.migrateExistingInstall(dB, uB, hB, pkg);
            Map<String, Object> recTxB = DevkitCrossPkgRelocator.readTransactionState(uB);
            byte[] subAfterB = Files.readAllBytes(subPyB.toPath());
            String localManB = Files.readString(new File(uB, ".devkit-manifest").toPath());
            check("中断恢复（scanFallback=true）限定 lib/python* 不碰 etc/profile，利用检查点 provenance 完成 rebase 并升至 rev=4",
                recTxB != null
                && "committed".equals(recTxB.get("phase"))
                && ((Number) recTxB.get("algorithmRev")).intValue() == DevkitCrossPkgRelocator.ALGORITHM_REV
                && listSize(recTxB.get("conflicts")) == 0
                && !new File(uB, DevkitCrossPkgRelocator.MARKER_V2_PENDING).exists()
                && localManB.contains(sha256Of(subAfterB) + " " + subAfterB.length + " lib/python3.14/subprocess.py"));

            // 11C. JMOD 重定位：清理 .reloc-tmp-jmod-* 且不产生 jmod-*.zip，同时支持批量条目流关闭与残留 .reloc-tmp-jmod-* 自动清扫
            File dC = new File(tmp, "jmod-reloc/data/user/0/" + pkg);
            File uC = new File(dC, "files/usr"), hC = new File(dC, "files/home");
            File jmodsDir = new File(uC, "lib/jvm/java-21-openjdk/jmods");
            jmodsDir.mkdirs();
            hC.mkdirs();
            String[][] manyEntries = new String[64][3];
            manyEntries[0] = new String[] { "conf/net.properties", "home=/data/data/ha.chi.neo/files/usr\n", "deflate" };
            for (int i = 1; i < manyEntries.length; i++) {
                manyEntries[i] = new String[] { "classes/p/C" + i + ".txt", "entry-" + i + "\n", "deflate" };
            }
            byte[] zipBody = buildTestZip(manyEntries, null, null);
            byte[] jmodOrig = concat(new byte[] { 'J', 'M', 1, 0 }, zipBody);
            File jmodFile = new File(jmodsDir, "java.base.jmod");
            Files.write(jmodFile.toPath(), jmodOrig);
            // 预置一个模拟上次崩溃残留的 .reloc-tmp-jmod-* 文件，验证不会被 looksLikeZip 误匹配且会被自动清扫
            File leftoverJmodTmp = new File(jmodsDir, ".reloc-tmp-jmod-java.base.jmod-12345");
            Files.writeString(leftoverJmodTmp.toPath(), "CRASH_LEFTOVER");
            check(".reloc-tmp-jmod-* 命名不匹配 looksLikeZip()",
                !DevkitRelocArchive.looksLikeZip(leftoverJmodTmp.getName()));

            boolean okC = DevkitCrossPkgRelocator.migrateExistingInstall(dC, uC, hC, pkg);
            byte[] jmodRebuilt = Files.readAllBytes(jmodFile.toPath());
            File[] dirAfter = jmodsDir.listFiles();
            boolean anyTempLeft = false;
            if (dirAfter != null) {
                for (File f : dirAfter) {
                    String n = f.getName();
                    if (n.startsWith("jmod-") || n.startsWith(".reloc-tmp-")) anyTempLeft = true;
                }
            }
            check("JMOD 重定位成功、保留 JM 4 字节头、清扫残留 .reloc-tmp-jmod-* 且不残留 jmod-*.zip",
                okC
                && jmodRebuilt.length > 26
                && jmodRebuilt[0] == 'J' && jmodRebuilt[1] == 'M' && jmodRebuilt[2] == 1 && jmodRebuilt[3] == 0
                && !leftoverJmodTmp.exists()
                && !anyTempLeft);
            File verifyStrip = new File(tmp, "verify-jmod-strip.zip");
            Files.write(verifyStrip.toPath(), Arrays.copyOfRange(jmodRebuilt, 4, jmodRebuilt.length));
            try (ZipFile zf = new ZipFile(verifyStrip)) {
                String netProps = new String(zf.getInputStream(zf.getEntry("conf/net.properties")).readAllBytes(), StandardCharsets.UTF_8);
                check("重建后的 JMOD 内文本路径正确重定位到 targetUsr",
                    ("home=" + uC.getPath() + "\n").equals(netProps) && zf.size() == manyEntries.length);
            }
        } finally {
            deleteTree(tmp);
        }
    }

    private static void testArchiveZipBombAndDuplicateEntryRefusal() throws Exception {
        File tmp = Files.createTempDirectory("reloc-zip-hardening-").toFile();
        try {
            String pkg = "ha.chi.codnexture";
            File dataDir = new File(tmp, "data/user/0/" + pkg);
            File usr = new File(dataDir, "files/usr");
            File home = new File(dataDir, "files/home");
            File libDir = new File(usr, "share/java");
            libDir.mkdirs();
            home.mkdirs();

            // 1) ZIP decompression bomb (> 256 MiB uncompressed): 260 MiB of zeros compresses to ~260 KiB
            File bombZip = new File(libDir, "bomb.jar");
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(bombZip.toPath()))) {
                byte[] zeros = new byte[1 << 20];
                for (int i = 0; i < 260; i++) {
                    zos.putNextEntry(new ZipEntry("pad/chunk-" + i + ".bin"));
                    zos.write(zeros);
                    zos.closeEntry();
                }
            }
            byte[] bombOrig = Files.readAllBytes(bombZip.toPath());

            boolean bombOk = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usr, home, pkg);
            Map<String, Object> bombTx = DevkitCrossPkgRelocator.readTransactionState(usr);
            String bombTxJson = bombTx == null ? "" : bombTx.toString();
            File[] leftAfterBomb = libDir.listFiles((d, n) -> n.startsWith(".reloc-tmp-"));
            check("超过 256 MiB 解压总量的 ZIP 炸弹被 zip_too_large 拒绝、原文件不动且无残留临时文件",
                !bombOk && bombTxJson.contains("zip_too_large")
                && Arrays.equals(bombOrig, Files.readAllBytes(bombZip.toPath()))
                && (leftAfterBomb == null || leftAfterBomb.length == 0));

            // 2) Truncated/corrupt ZIP after initial valid hit -> cleanly recorded as refusal, preserves original bytes, zero temp residue
            File dataDir2 = new File(tmp, "corrupt/data/user/0/" + pkg);
            File usr2 = new File(dataDir2, "files/usr");
            File home2 = new File(dataDir2, "files/home");
            File libDir2 = new File(usr2, "share/java");
            libDir2.mkdirs();
            home2.mkdirs();
            File badZip = new File(libDir2, "corrupt.jar");
            byte[] validZip = buildTestZip(new String[][] {
                { "cfg.properties", "home=/data/data/ha.chi.neo/files/usr\n", "deflate" },
            }, null, null);
            byte[] truncated = Arrays.copyOf(validZip, Math.max(10, validZip.length - 12));
            Files.write(badZip.toPath(), truncated);
            boolean badOk = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir2, usr2, home2, pkg);
            Map<String, Object> badTx = DevkitCrossPkgRelocator.readTransactionState(usr2);
            File[] leftAfterBad = libDir2.listFiles((d, n) -> n.startsWith(".reloc-tmp-"));
            check("损坏截断 ZIP 被安全收口为 refusal、保留原文件且不留临时文件",
                !badOk && badTx != null && listSize(badTx.get("refusals")) >= 1
                && Arrays.equals(truncated, Files.readAllBytes(badZip.toPath()))
                && (leftAfterBad == null || leftAfterBad.length == 0));

            // 3) 合法 22B 空 ZIP (PK\x05\x06) 必须放通而非误判 zip_corrupt
            File dataDir3 = new File(tmp, "empty/data/user/0/" + pkg);
            File usr3 = new File(dataDir3, "files/usr");
            File home3 = new File(dataDir3, "files/home");
            File libDir3 = new File(usr3, "share/java");
            libDir3.mkdirs(); home3.mkdirs();
            File emptyZip = new File(libDir3, "empty.jar");
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(emptyZip.toPath()))) { zos.finish(); }
            check("合法 22B 空 ZIP (EOCD) 不误判 zip_corrupt",
                DevkitCrossPkgRelocator.migrateExistingInstall(dataDir3, usr3, home3, pkg));

            // 4) 改写撞名重复条目（data/data/ha.chi.neo/... 与 data/user/0/ha.chi.neo/... 改写后撞名）必须以 zip_duplicate_entry 拒绝
            File dataDir4 = new File(tmp, "dup/data/user/0/" + pkg);
            File usr4 = new File(dataDir4, "files/usr");
            File home4 = new File(dataDir4, "files/home");
            File libDir4 = new File(usr4, "share/java");
            libDir4.mkdirs(); home4.mkdirs();
            File dupZip = new File(libDir4, "dup-collision.jar");
            byte[] dupBytes = buildTestZip(new String[][] {
                { "data/data/ha.chi.neo/files/usr/a.txt", "v1\n", "stored" },
                { "data/user/0/ha.chi.neo/files/usr/a.txt", "v2\n", "stored" },
            }, null, null);
            Files.write(dupZip.toPath(), dupBytes);
            boolean dupOk = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir4, usr4, home4, pkg);
            Map<String, Object> dupTx = DevkitCrossPkgRelocator.readTransactionState(usr4);
            check("改写后撞名重复条目在 Pass 1 被 zip_duplicate_entry 拒绝并保留原件",
                !dupOk && dupTx != null && dupTx.toString().contains("zip_duplicate_entry")
                && Arrays.equals(dupBytes, Files.readAllBytes(dupZip.toPath())));

            // 5) 损坏 DEFLATE 流（EOCD 完好但条目载荷被截断）抛 EOFException 时必须被捕获转为 zip_corrupt 而非整事务崩溃
            File dataDir5 = new File(tmp, "eof/data/user/0/" + pkg);
            File usr5 = new File(dataDir5, "files/usr");
            File home5 = new File(dataDir5, "files/home");
            File libDir5 = new File(usr5, "share/java");
            libDir5.mkdirs(); home5.mkdirs();
            File eofZip = new File(libDir5, "corrupt-deflate.jar");
            byte[] goodZip = buildTestZip(new String[][] {
                { "cfg.properties", "home=/data/data/ha.chi.neo/files/usr\n" + "x".repeat(256), "deflate" },
            }, null, null);
            // 仅把压缩载荷区的字节清零破坏 zlib 尾流，保持 LFH 与 CEN/EOCD 结构完好，使 ZipFile 构造成功而读条目流时触发 ZipException/EOFException
            byte[] damaged = Arrays.copyOf(goodZip, goodZip.length);
            int lfhNameLen = (damaged[26] & 0xFF) | ((damaged[27] & 0xFF) << 8);
            int lfhExtraLen = (damaged[28] & 0xFF) | ((damaged[29] & 0xFF) << 8);
            int payloadOff = 30 + lfhNameLen + lfhExtraLen;
            for (int i = payloadOff; i < Math.min(payloadOff + 16, damaged.length - 22); i++) damaged[i] ^= (byte) 0xFF;
            Files.write(eofZip.toPath(), damaged);
            boolean eofOk = DevkitCrossPkgRelocator.migrateExistingInstall(dataDir5, usr5, home5, pkg);
            Map<String, Object> eofTx = DevkitCrossPkgRelocator.readTransactionState(usr5);
            check("损坏 DEFLATE 压缩流安全收口为 zip_corrupt refusal 并保留原件",
                !eofOk && eofTx != null && eofTx.toString().contains("zip_corrupt")
                && Arrays.equals(damaged, Files.readAllBytes(eofZip.toPath())));
        } finally {
            deleteTree(tmp);
        }
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        Path p = f.toPath();
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isSymbolicLink(p) && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        try { Files.deleteIfExists(p); } catch (IOException ignored) { /* 清理临时目录忽略错误 */ }
    }
}
