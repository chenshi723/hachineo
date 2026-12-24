package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 异包工具包事务性重定位：按 UTF-8 字节长校验 RelocationPlan，执行 pending->payloadVerified->metadataRebased->fullVerified->committed
 * 5 阶段事务，软链先删后建复验（禁 rename 防 Flyme 死锁），持锁超 2 分钟不强抢，冲突/拒绝时保留原件并禁落 MARKER_V2。
 */
public final class DevkitCrossPkgRelocator {
    private DevkitCrossPkgRelocator() {}

    static final int ALGORITHM_REV = 4;
    static final String MARKER_V2 = ".devkit-crosspkg-v2";
    static final String MARKER_V2_PENDING = ".devkit-crosspkg-v2.pending";
    static final String TX_STATE_FILE = ".devkit-reloc-tx.json";
    static final String CONFLICT_BACKUP_DIR = ".devkit-reloc-backups";
    private static final String TX_LOCK_NAME = ".devkit-reloc.lock";
    static final String[] FOREIGN_DEVKIT_PKGS = { "ha.chi.neo", "cc.codroid", "com.termux" };
    static final int SRC_PKG_LEN = 10;
    private static final int GLIBC_PREFIX_LEN = 37;
    private static final int GLIBC_ETC_PREFIX_LEN = 41;
    static final long MAX_TEXT_RELOC_BYTES = 4L << 20;

    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(int processed, int total, int rewritten);
    }

    @FunctionalInterface
    public interface PhaseObserver {
        void onPhase(String phase);
    }

    public static final class RelocationPlan {
        public final String sourcePackage, targetPackage, canonicalRoot, devkitSha, shortUsrAlias, shortHomeAlias, rejectionReason;
        public final List<String> aliases;
        public final int algorithmRev, sourcePkgUtf8Bytes, targetPkgUtf8Bytes;
        public final boolean elfRelocatable, glibcEtcOnlyFallback, valid;

        RelocationPlan(
            String sourcePackage, String targetPackage, String canonicalRoot, List<String> aliases,
            String devkitSha, int algorithmRev, int sourcePkgUtf8Bytes, int targetPkgUtf8Bytes,
            String shortUsrAlias, String shortHomeAlias, boolean elfRelocatable, boolean glibcEtcOnlyFallback,
            boolean valid, String rejectionReason
        ) {
            this.sourcePackage = sourcePackage;
            this.targetPackage = targetPackage;
            this.canonicalRoot = canonicalRoot;
            this.aliases = Collections.unmodifiableList(new ArrayList<>(aliases));
            this.devkitSha = devkitSha;
            this.algorithmRev = algorithmRev;
            this.sourcePkgUtf8Bytes = sourcePkgUtf8Bytes;
            this.targetPkgUtf8Bytes = targetPkgUtf8Bytes;
            this.shortUsrAlias = shortUsrAlias;
            this.shortHomeAlias = shortHomeAlias;
            this.elfRelocatable = elfRelocatable;
            this.glibcEtcOnlyFallback = glibcEtcOnlyFallback;
            this.valid = valid;
            this.rejectionReason = rejectionReason;
        }

        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourcePackage", sourcePackage);
            m.put("targetPackage", targetPackage);
            m.put("canonicalRoot", canonicalRoot);
            m.put("aliases", aliases);
            m.put("devkitSha", devkitSha);
            m.put("algorithmRev", algorithmRev);
            m.put("sourcePkgUtf8Bytes", sourcePkgUtf8Bytes);
            m.put("targetPkgUtf8Bytes", targetPkgUtf8Bytes);
            if (shortUsrAlias != null) m.put("shortUsrAlias", shortUsrAlias);
            if (shortHomeAlias != null) m.put("shortHomeAlias", shortHomeAlias);
            m.put("elfRelocatable", elfRelocatable);
            m.put("glibcEtcOnlyFallback", glibcEtcOnlyFallback);
            m.put("valid", valid);
            if (rejectionReason != null) m.put("rejectionReason", rejectionReason);
            return m;
        }
    }

    public static final class RelocateStats {
        public int symlinks, textFiles, elfFiles, elfHits, zipFiles, glibcLibs, glibcHits, mirrorDirs, mirrorFiles;
        public final Set<String> modified = new HashSet<>();
        final Map<String, String> modifiedHashes = new HashMap<>();
        final Map<String, String> beforeDigests = new HashMap<>();
        final List<Map<String, Object>> entries = new ArrayList<>();
        final List<Map<String, Object>> conflicts = new ArrayList<>();
        final List<Map<String, Object>> refusals = new ArrayList<>();
        boolean cancelled;

        boolean hasConflictsOrRefusals() { return !conflicts.isEmpty() || !refusals.isEmpty(); }
    }

    static int utf8ByteLength(String s) {
        return s == null ? -1 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    static boolean isPureAsciiPkg(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c >= 0x7f || c == '/' || c == '\\') return false;
        }
        return true;
    }

    static String shortUsrName(String appPkg) {
        if (!isPureAsciiPkg(appPkg)) return null;
        int len = utf8ByteLength(appPkg);
        if (len <= SRC_PKG_LEN || len > SRC_PKG_LEN + 8) return null;
        int uLen = 9 + SRC_PKG_LEN - len;
        return uLen == 1 ? "u" : (uLen == 2 ? "us" : "usrlink0".substring(0, uLen));
    }

    static String shortHomeName(String appPkg) {
        if (!isPureAsciiPkg(appPkg)) return null;
        int len = utf8ByteLength(appPkg);
        if (len <= SRC_PKG_LEN || len > SRC_PKG_LEN + 8) return null;
        int hLen = 10 + SRC_PKG_LEN - len;
        return hLen == 2 ? "hm" : (hLen == 3 ? "hom" : "homelink0".substring(0, hLen));
    }

    static String glibcEqualLenReplacement(String appPkg) { return paddedFilesLink(appPkg, GLIBC_PREFIX_LEN, 'g', false); }
    static String glibcEtcEqualLenReplacement(String appPkg) { return paddedFilesLink(appPkg, GLIBC_ETC_PREFIX_LEN, 'e', true); }

    private static String paddedFilesLink(String appPkg, int targetLen, char leaf, boolean requireOverGlibc) {
        if (!isPureAsciiPkg(appPkg)) return null;
        int baseLen = 11 + utf8ByteLength(appPkg) + 7 + 1;
        if (baseLen > targetLen || (requireOverGlibc && baseLen <= GLIBC_PREFIX_LEN)) return null;
        StringBuilder sb = new StringBuilder(targetLen).append("/data/data/").append(appPkg).append("/files/");
        for (int i = 0, pad = targetLen - baseLen; i < pad; i++) sb.append('/');
        return sb.append(leaf).toString();
    }

    public static RelocationPlan createPlan(String sourcePackage, String targetPackage, File usrDir, String devkitSha) {
        String src = (sourcePackage == null || sourcePackage.isEmpty()) ? "ha.chi.neo" : sourcePackage;
        String dst = targetPackage == null ? "" : targetPackage;
        String canonRoot = usrDir != null ? stripTrailingSlashes(usrDir.getPath()) : ("/data/user/0/" + dst + "/files/usr");
        String sha = (devkitSha != null && !devkitSha.isEmpty()) ? devkitSha : DevkitRelocVerify.readDevkitSha(usrDir);
        int srcBytes = utf8ByteLength(src), dstBytes = utf8ByteLength(dst);
        String uAlias = null, hAlias = null, reject = null;
        boolean elfOk = false, glibcEtcOnly = false, valid = isPureAsciiPkg(dst);
        if (!valid) {
            reject = "invalid_or_non_ascii_target_package";
        } else if (dstBytes == SRC_PKG_LEN) {
            uAlias = "files/usr"; hAlias = "files/home"; elfOk = true;
        } else if (dstBytes > SRC_PKG_LEN && dstBytes <= SRC_PKG_LEN + 8) {
            uAlias = shortUsrName(dst); hAlias = shortHomeName(dst); elfOk = uAlias != null && hAlias != null;
        } else if (dstBytes > SRC_PKG_LEN + 8) {
            glibcEtcOnly = glibcEtcEqualLenReplacement(dst) != null;
            reject = "target_pkg_utf8_bytes_exceeds_equal_len_limit:" + dstBytes;
        } else {
            reject = "target_pkg_utf8_bytes_shorter_than_source:" + dstBytes;
        }
        Set<String> aliasSet = new LinkedHashSet<>();
        aliasSet.add(canonRoot);
        if (!dst.isEmpty()) {
            aliasSet.add("/data/data/" + dst + "/files/usr");
            aliasSet.add("/data/user/0/" + dst + "/files/usr");
            if (uAlias != null && !"files/usr".equals(uAlias)) {
                aliasSet.add("/data/data/" + dst + "/" + uAlias);
                aliasSet.add("/data/user/0/" + dst + "/" + uAlias);
            }
        }
        return new RelocationPlan(src, dst, canonRoot, new ArrayList<>(aliasSet), sha, ALGORITHM_REV,
            srcBytes, dstBytes, uAlias, hAlias, elfOk, glibcEtcOnly, valid, reject);
    }

    public static Map<String, Object> readTransactionState(File usrDir) { return DevkitRelocVerify.readTransactionState(usrDir); }

    public static void ensureShortSymlinks(File dataDir) throws IOException {
        if (dataDir != null) ensureShortSymlinks(dataDir, dataDir.getName());
    }

    public static void ensureShortSymlinks(File dataDir, String appPkg) throws IOException {
        if (dataDir == null || isNativeOrEmpty(appPkg)) return;
        String u = shortUsrName(appPkg), h = shortHomeName(appPkg);
        if (u != null) ensureSymlinkTarget(new File(dataDir, u), "files/usr");
        if (h != null) ensureSymlinkTarget(new File(dataDir, h), "files/home");
    }

    static void ensureGlibcShortSymlink(File filesDir, String appPkg) throws IOException {
        if (filesDir == null || isNativeOrEmpty(appPkg) || shortUsrName(appPkg) != null) return;
        if (glibcEtcEqualLenReplacement(appPkg) != null) ensureSymlinkTarget(new File(filesDir, "e"), "usr/glibc/etc");
    }

    static void writeMigrationMarker(File usrDir, String appPkg) throws IOException {
        if (usrDir != null && usrDir.isDirectory() && !isNativeOrEmpty(appPkg)) {
            byte[] data = (appPkg + "\n").getBytes(StandardCharsets.UTF_8);
            DevkitRelocIo.writeAtomicPreserveMode(new File(usrDir, MARKER_V2), data, 0, data.length);
        }
    }

    public static boolean needsMigration(File usrDir, String appPkg) {
        if (usrDir == null || !usrDir.isDirectory() || isNativeOrEmpty(appPkg)) return false;
        File marker = new File(usrDir, MARKER_V2);
        if (!marker.isFile()) return true;
        try { return !appPkg.equals(new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8).trim()); }
        catch (IOException ignored) { /* 读标记失败则视为仍需执行幂等迁移 */ return true; }
    }

    static RelocateStats relocateFreshInstall(File usrDir, File filesDir, File homeDir, String appPkg) throws IOException {
        RelocationPlan plan = createPlan("ha.chi.neo", appPkg, usrDir, null);
        RelocateStats stats = relocateCrossPkgInternal(usrDir, filesDir, homeDir, appPkg, plan, null, null);
        if (stats.cancelled) return stats;
        if (stats.hasConflictsOrRefusals()) {
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "failed", stats, null);
            return stats;
        }
        List<Map<String, Object>> baselineConflicts = new ArrayList<>();
        if (stats.mirrorDirs > 0 || !stats.modified.isEmpty()) {
            DevkitRelocVerify.rebaseAllManifests(usrDir, homeDir, appPkg, stats.modified, stats.modifiedHashes,
                stats.beforeDigests, null, false, null, null, baselineConflicts);
        }
        if (!baselineConflicts.isEmpty()) {
            stats.conflicts.addAll(baselineConflicts);
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "failed", stats, null);
            return stats;
        }
        File dataDir = filesDir != null ? filesDir.getParentFile()
            : (usrDir != null && usrDir.getParentFile() != null ? usrDir.getParentFile().getParentFile() : null);
        if (!DevkitRelocVerify.verifyFullRelocationResult(dataDir, usrDir, homeDir, appPkg, stats)) {
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "failed", stats, null);
            return stats;
        }
        writeMigrationMarker(usrDir, appPkg);
        if (usrDir != null) Files.deleteIfExists(new File(usrDir, MARKER_V2_PENDING).toPath());
        DevkitRelocVerify.persistTransactionState(usrDir, plan, "committed", stats, null);
        return stats;
    }

    static void verifyFreshRelocationCommitted(File usrDir, String appPkg, RelocateStats stats) throws IOException {
        if (stats == null) {
            throw new IOException("cross-package relocation failed (retryable): null stats");
        }
        if (stats.cancelled) {
            throw new IOException("cross-package relocation cancelled (retryable)");
        }
        if (stats.hasConflictsOrRefusals()) {
            throw new IOException("cross-package relocation failed (retryable): " + summarizeIssues(stats));
        }
        if (!isNativeOrEmpty(appPkg)) {
            File marker = usrDir == null ? null : new File(usrDir, MARKER_V2);
            if (marker == null || !marker.isFile() || Files.isSymbolicLink(marker.toPath())) {
                throw new IOException("cross-package relocation marker missing (retryable)");
            }
            String got = new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8).trim();
            if (!appPkg.equals(got)) {
                throw new IOException("cross-package relocation marker mismatch (retryable)");
            }
            if (new File(usrDir, MARKER_V2_PENDING).exists()) {
                throw new IOException("cross-package relocation pending marker still present (retryable)");
            }
            Map<String, Object> tx = readTransactionState(usrDir);
            if (tx != null && !"committed".equals(tx.get("phase"))) {
                throw new IOException("cross-package relocation tx not committed: " + tx.get("phase") + " (retryable)");
            }
        }
    }

    private static String summarizeIssues(RelocateStats stats) {
        StringBuilder sb = new StringBuilder();
        sb.append("conflicts=").append(stats.conflicts.size()).append(", refusals=").append(stats.refusals.size());
        Map<String, Object> first = !stats.conflicts.isEmpty() ? stats.conflicts.get(0)
            : (!stats.refusals.isEmpty() ? stats.refusals.get(0) : null);
        if (first != null) {
            sb.append(" [").append(first.get("kind")).append(": ").append(first.get("rel")).append("]");
        }
        return sb.toString();
    }

    public static boolean migrateExistingInstall(File dataDir, File usrDir, File homeDir) throws IOException {
        return migrateExistingInstall(dataDir, usrDir, homeDir, dataDir != null ? dataDir.getName() : null, null);
    }

    public static boolean migrateExistingInstall(File dataDir, File usrDir, File homeDir, String appPkg) throws IOException {
        return migrateExistingInstall(dataDir, usrDir, homeDir, appPkg, null);
    }

    public static boolean migrateExistingInstall(File dataDir, File usrDir, File homeDir, String appPkg, ProgressListener listener) throws IOException {
        return migrateExistingInstall(dataDir, usrDir, homeDir, appPkg, listener, null);
    }

    public static boolean migrateExistingInstall(File dataDir, File usrDir, File homeDir, String appPkg, ProgressListener listener, BooleanSupplier shouldCancel) throws IOException {
        return migrateExistingInstallWithObserver(dataDir, usrDir, homeDir, appPkg, listener, shouldCancel, null);
    }

    /** 完整 5 阶段事务迁移（pending -> payloadVerified -> metadataRebased -> fullVerified -> committed）。 */
    public static boolean migrateExistingInstallWithObserver(
        File dataDir, File usrDir, File homeDir, String appPkg,
        ProgressListener listener, BooleanSupplier shouldCancel, PhaseObserver phaseObserver
    ) throws IOException {
        if (isCancelled(shouldCancel)) return false;
        if (usrDir == null || !usrDir.isDirectory() || isNativeOrEmpty(appPkg)) { ensureShortSymlinks(dataDir, appPkg); return false; }
        DevkitRelocIo.RelocLock txLock = DevkitRelocIo.tryAcquireExclusiveLock(
            new File(new File(usrDir, "tmp"), TX_LOCK_NAME), DevkitNestedMirrorRelocator.HEAL_LOCK_STALE_MS);
        if (txLock == null) return false;
        try (DevkitRelocIo.RelocLock ignoredLock = txLock) {
            File marker = new File(usrDir, MARKER_V2), pending = new File(usrDir, MARKER_V2_PENDING);
            if (marker.isFile()) {
                try {
                    if (appPkg.equals(new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8).trim())) {
                        DevkitRelocVerify.verifyAndEnsureShortSymlinks(dataDir, usrDir, homeDir, appPkg, null);
                        DevkitNestedMirrorRelocator.healNestedMirrors(usrDir, appPkg, false);
                        if (DevkitRelocArchive.healPythonStdlibIfNeeded(usrDir, homeDir, appPkg, shouldCancel)) Files.deleteIfExists(pending.toPath());
                        return false;
                    }
                } catch (IOException ignored) { /* 读标记失败则重新执行幂等迁移 */ }
            }
            if (isCancelled(shouldCancel)) return false;
            boolean recovering = pending.exists();
            Map<String, String[]> prevProven = DevkitRelocVerify.loadProvenTxDigests(usrDir);
            RelocationPlan plan = createPlan("ha.chi.neo", appPkg, usrDir, null);

            byte[] pendBytes = (appPkg + "\n").getBytes(StandardCharsets.UTF_8);
            DevkitRelocIo.writeAtomicPreserveMode(pending, pendBytes, 0, pendBytes.length);
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "pending", null, phaseObserver);

            DevkitRelocIo.ProgressReporter reporter = listener != null
                ? new DevkitRelocIo.ProgressReporter(listener, DevkitRelocIo.estimateManifestFileCount(usrDir)) : null;
            if (reporter != null) reporter.emitStart();
            RelocateStats stats = relocateCrossPkgInternal(usrDir, usrDir.getParentFile(), homeDir, appPkg, plan, reporter, shouldCancel);
            if (stats.cancelled || isCancelled(shouldCancel)) return false;
            if (stats.hasConflictsOrRefusals()) {
                DevkitRelocVerify.persistTransactionState(usrDir, plan, "failed", stats, phaseObserver);
                return false;
            }
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "payloadVerified", stats, phaseObserver);

            List<Map<String, Object>> baselineConflicts = new ArrayList<>();
            boolean rebased = DevkitRelocVerify.rebaseAllManifests(
                usrDir, homeDir, appPkg, stats.modified, stats.modifiedHashes, stats.beforeDigests, prevProven,
                recovering || stats.modified.isEmpty(), reporter != null ? reporter::heartbeat : null, shouldCancel, baselineConflicts);
            if (!rebased || isCancelled(shouldCancel)) return false;
            if (!baselineConflicts.isEmpty()) {
                stats.conflicts.addAll(baselineConflicts);
                DevkitRelocVerify.persistTransactionState(usrDir, plan, "failed", stats, phaseObserver);
                return false;
            }
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "metadataRebased", stats, phaseObserver);

            if (!DevkitRelocVerify.verifyFullRelocationResult(dataDir, usrDir, homeDir, appPkg, stats)) {
                DevkitRelocVerify.persistTransactionState(usrDir, plan, "failed", stats, phaseObserver);
                return false;
            }
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "fullVerified", stats, phaseObserver);

            writeMigrationMarker(usrDir, appPkg);
            DevkitRelocVerify.persistTransactionState(usrDir, plan, "committed", stats, phaseObserver);
            Files.deleteIfExists(pending.toPath());
            if (reporter != null) reporter.emitDone();
            return true;
        }
    }

    static RelocateStats relocateCrossPkg(File usrDir, File filesDir, String appPkg) throws IOException {
        return relocateCrossPkg(usrDir, filesDir, filesDir != null ? new File(filesDir, "home") : null, appPkg);
    }

    static RelocateStats relocateCrossPkg(File usrDir, File filesDir, File homeDir, String appPkg) throws IOException {
        return relocateCrossPkgInternal(usrDir, filesDir, homeDir, appPkg, createPlan("ha.chi.neo", appPkg, usrDir, null), null, null);
    }

    static boolean isCancelled(BooleanSupplier shouldCancel) {
        return shouldCancel != null && shouldCancel.getAsBoolean();
    }

    static List<String[]> buildTextPairs(File usrDir, File resolvedHome, String appPkg) {
        return DevkitRelocIo.buildTextPairs(usrDir, resolvedHome, appPkg);
    }

    private static RelocateStats relocateCrossPkgInternal(
        File usrDir, File filesDir, File homeDir, String appPkg,
        RelocationPlan plan, DevkitRelocIo.ProgressReporter reporter, BooleanSupplier shouldCancel
    ) throws IOException {
        RelocateStats stats = new RelocateStats();
        if (usrDir == null || !usrDir.isDirectory() || isNativeOrEmpty(appPkg)) return stats;
        String targetUsr = stripTrailingSlashes(usrDir.getPath());
        File resolvedHome = homeDir != null ? homeDir : (filesDir != null ? new File(filesDir, "home")
            : (usrDir.getParentFile() != null ? new File(usrDir.getParentFile(), "home") : null));
        String targetHome = resolvedHome != null ? stripTrailingSlashes(resolvedHome.getPath()) : null;
        List<String[]> textPairs = buildTextPairs(usrDir, resolvedHome, appPkg);
        if (textPairs.isEmpty()) return stats;
        List<String> prot = new ArrayList<>(4);
        addDataAliasPaths(prot, targetUsr);
        if (targetHome != null && !targetHome.equals(targetUsr)) addDataAliasPaths(prot, targetHome);

        File dataDir = filesDir != null ? filesDir.getParentFile()
            : (usrDir.getParentFile() != null ? usrDir.getParentFile().getParentFile() : null);
        boolean aliasVerified = DevkitRelocVerify.verifyAndEnsureShortSymlinks(dataDir, usrDir, resolvedHome, appPkg, stats);
        ensureGlibcShortSymlink(filesDir, appPkg);

        MessageDigest sha = DevkitRelocIo.newSha256();
        DevkitNestedMirrorRelocator.MirrorSpec mirrorSpec = DevkitNestedMirrorRelocator.buildMirrorSpec(usrDir, appPkg);
        if (mirrorSpec != null) {
            DevkitRelocArchive.MoveContext moveCtx = new DevkitRelocArchive.MoveContext(
                usrDir, new File(usrDir, CONFLICT_BACKUP_DIR),
                DevkitRelocVerify.loadAllOriginalManifestDigests(usrDir, mirrorSpec), stats.conflicts, stats.entries, sha);
            int[] dirCount = new int[1];
            stats.mirrorFiles = DevkitNestedMirrorRelocator.relocateAllNestedMirrors(
                usrDir, mirrorSpec, textPairs, prot, moveCtx, shouldCancel, dirCount);
            stats.mirrorDirs = dirCount[0];
            if (isCancelled(shouldCancel)) { stats.cancelled = true; return stats; }
        }

        boolean canRewriteElf = aliasVerified && plan != null && plan.elfRelocatable;
        List<byte[][]> elfPairs = aliasVerified ? buildElfPairs(appPkg) : List.of();
        DevkitByteScanner.PairScanner elfScanner = elfPairs.isEmpty() ? null : new DevkitByteScanner.PairScanner(elfPairs);
        boolean fallbackGlibcEtcOnly = aliasVerified && shortUsrName(appPkg) == null
            && utf8ByteLength(appPkg) != SRC_PKG_LEN && glibcEtcEqualLenReplacement(appPkg) != null;
        int bufOverlap = elfScanner != null ? elfScanner.overlapBytes() : DevkitByteScanner.ELF_OVERLAP_BYTES;
        byte[] ioBuf = null;
        ArrayDeque<String> dirs = new ArrayDeque<>();
        dirs.push("");
        while (!dirs.isEmpty()) {
            if (isCancelled(shouldCancel)) { stats.cancelled = true; return stats; }
            String relDir = dirs.pop();
            File[] kids = (relDir.isEmpty() ? usrDir : new File(usrDir, relDir)).listFiles();
            if (kids == null) continue;
            for (File f : kids) {
                if (isCancelled(shouldCancel)) { stats.cancelled = true; return stats; }
                String name = f.getName();
                Path fp = f.toPath();
                if (name.startsWith(".reloc-lnk-") || name.startsWith(".reloc-tmp-")) {
                    try { Files.deleteIfExists(fp); } catch (IOException ignored) { /* 清理历史残留临时文件 */ }
                    continue;
                }
                String rel = relDir.isEmpty() ? name : relDir + "/" + name;
                if (rel.equals(TX_STATE_FILE) || rel.equals(CONFLICT_BACKUP_DIR)
                    || rel.equals(MARKER_V2) || rel.equals(MARKER_V2_PENDING)) continue;
                BasicFileAttributes attrs;
                try { attrs = Files.readAttributes(fp, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
                catch (IOException ignored) { /* 并发消失或无权访问条目跳过 */ continue; }
                if (attrs.isSymbolicLink()) {
                    boolean changed = relocateSymlinkEntry(f, fp, rel, textPairs, prot, stats);
                    if (reporter != null) reporter.onFile(changed, false);
                    continue;
                }
                if (attrs.isDirectory()) {
                    if (!"tmp".equals(rel) && !CONFLICT_BACKUP_DIR.equals(rel)) dirs.push(rel);
                    continue;
                }
                if (!attrs.isRegularFile()) continue;
                long fileSize = attrs.size();
                if (DevkitRelocArchive.looksLikeZip(name)) {
                    boolean zr = DevkitRelocArchive.relocateZipEntry(f, rel, appPkg, textPairs, prot, elfScanner, canRewriteElf, sha, shouldCancel, stats);
                    if (isCancelled(shouldCancel)) { stats.cancelled = true; return stats; }
                    if (reporter != null) reporter.onFile(zr, fileSize > DevkitByteScanner.ELF_CHUNK_BYTES);
                    continue;
                }
                if (isPythonBytecodeRel(rel) && fileSize > 0L && fileSize <= MAX_TEXT_RELOC_BYTES) {
                    boolean removed = DevkitRelocArchive.deleteStaleForeignPyc(f, appPkg);
                    if (reporter != null) reporter.onFile(removed, false);
                    continue;
                }
                boolean mayElf = fileSize >= 4L && !isElfSkipPath(rel) && DevkitByteScanner.mayContainElf(rel, name);
                boolean wantElf = mayElf && elfScanner != null && (!fallbackGlibcEtcOnly || (rel.startsWith("glibc/lib/") && name.contains(".so")));
                boolean wantText = fileSize > 0L && fileSize <= MAX_TEXT_RELOC_BYTES && isRelocatableTextPath(rel);
                if (!mayElf && !wantText) { if (reporter != null) reporter.onFile(false, false); continue; }
                if (ioBuf == null) ioBuf = new byte[DevkitByteScanner.ELF_CHUNK_BYTES + bufOverlap];
                boolean rewritten = DevkitRelocArchive.relocateRegularEntry(usrDir, f, rel, name, fileSize, appPkg, mirrorSpec, textPairs, prot,
                    elfScanner, aliasVerified, mayElf, wantElf, wantText, ioBuf, sha, shouldCancel, stats);
                if (stats.cancelled) return stats;
                if (reporter != null) reporter.onFile(rewritten, fileSize > DevkitByteScanner.ELF_CHUNK_BYTES);
            }
        }
        if (mirrorSpec != null && !isCancelled(shouldCancel)) {
            DevkitNestedMirrorRelocator.syncAllFilesLists(usrDir, mirrorSpec, stats.modified, stats.modifiedHashes, sha);
        }
        return stats;
    }

    private static boolean relocateSymlinkEntry(
        File f, Path fp, String rel, List<String[]> textPairs, List<String> prot, RelocateStats stats
    ) throws IOException {
        String lt;
        try { lt = Files.readSymbolicLink(fp).toString(); } catch (IOException ignored) { /* 无法读取软链则跳过 */ return false; }
        String nt = rewriteForeignPath(lt, textPairs, prot);
        if (nt == null) return false;
        replaceSymlinkSafe(f, nt);
        String verified = Files.readSymbolicLink(fp).toString();
        if (!nt.equals(verified)) {
            DevkitRelocVerify.addIssue(stats.conflicts, rel, "symlink_verify_failed", null, "expected " + nt + " got " + verified);
            return false;
        }
        DevkitRelocVerify.recordSymlinkEntry(stats, rel, lt, nt);
        stats.symlinks++;
        return true;
    }

    static boolean isElfSkipPath(String rel) {
        return rel.equals("glibc/lib/ld-linux-aarch64.so.1") || rel.startsWith("lib/libtermux-exec")
            || rel.startsWith("lib/libtermux-core") || rel.startsWith("libexec/installed-tests/termux-");
    }

    static boolean isNativeOrEmpty(String appPkg) {
        return appPkg == null || appPkg.isEmpty() || "ha.chi.neo".equals(appPkg);
    }

    static List<byte[][]> buildElfPairs(String appPkg) { return DevkitRelocIo.buildElfPairs(appPkg); }
    static String stripTrailingSlashes(String s) { return DevkitRelocIo.stripTrailingSlashes(s); }
    static String rewriteForeignPath(String lt, List<String[]> pairs, List<String> prot) { return DevkitRelocIo.rewriteForeignPath(lt, pairs, prot); }
    static String replaceIdempotentMulti(String text, List<String[]> pairs, List<String> prot) { return DevkitRelocIo.replaceIdempotentMulti(text, pairs, prot); }
    static boolean isBinaryContent(byte[] b, int len) { return DevkitRelocIo.isBinaryContent(b, len); }

    static boolean isRelocatableTextPath(String rel) {
        if (DevkitNestedMirrorRelocator.isManifestOrFilesMeta(rel)) return false;
        if (rel.equals("libexec/devkit/first-run.sh") || rel.startsWith("libexec/devkit/postinst/")) return true;
        if (rel.startsWith("libexec/devkit/modules/") && (rel.endsWith("/first-run.sh") || rel.contains("/postinst/"))) return true;
        if (rel.startsWith("bin/") || rel.startsWith("libexec/") || rel.startsWith("glibc/bin/") || rel.startsWith("etc/") || rel.startsWith("glibc/etc/") || rel.contains("/bin/")) return true;
        if (rel.endsWith(".pc") || rel.endsWith(".la") || rel.endsWith(".cmake")) return true;
        if (rel.equals("glibc/lib/libc.so") || rel.equals("glibc/lib/libm.so") || rel.equals("include/node/config.gypi") || DevkitNestedMirrorRelocator.isDpkgListPath(rel)) return true;
        if (rel.startsWith("lib/node_modules/") || rel.startsWith("share/bash-completion/") || rel.startsWith("share/awk/") || rel.startsWith("share/git-core/") || rel.startsWith("share/examples/")) return true;
        return isRelocatablePythonTextPath(rel);
    }

    static boolean isRelocatablePythonTextPath(String rel) {
        if (rel == null || !rel.startsWith("lib/python") || rel.contains("/__pycache__/")) return false;
        return rel.endsWith(".py") || rel.endsWith(".json") || rel.endsWith(".cfg")
            || rel.endsWith(".ini") || rel.endsWith(".pth") || rel.endsWith(".sh")
            || rel.endsWith(".txt") || rel.endsWith("/Makefile");
    }

    static boolean isPythonBytecodeRel(String rel) {
        return rel != null && rel.startsWith("lib/python") && rel.contains("/__pycache__/")
            && (rel.endsWith(".pyc") || rel.endsWith(".pyo"));
    }

    static String swapDataUser0Alias(String p) {
        if (p == null) return null;
        if (p.startsWith("/data/user/0/")) return "/data/data/" + p.substring("/data/user/0/".length());
        if (p.startsWith("/data/data/")) return "/data/user/0/" + p.substring("/data/data/".length());
        return null;
    }

    static void addDataAliasPaths(List<String> out, String p) {
        if (p == null || p.isEmpty()) return;
        if (!out.contains(p)) out.add(p);
        String alt = swapDataUser0Alias(p);
        if (alt != null && !out.contains(alt)) out.add(alt);
    }

    public static int healNestedMirrors(File usrDir, String appPkg) throws IOException {
        return DevkitNestedMirrorRelocator.healNestedMirrors(usrDir, appPkg);
    }

    private static void ensureSymlinkTarget(File link, String target) throws IOException {
        Path lp = link.toPath();
        if (Files.isSymbolicLink(lp)) {
            try { if (target.equals(Files.readSymbolicLink(lp).toString())) return; }
            catch (IOException ignored) { /* 读软链失败则先删后建 */ }
        }
        replaceSymlinkSafe(link, target);
    }

    /** 移动文件/目录/软链：软链改用读目标→新建→删源（禁调 rename 防魅族 Flyme 内核 bb_inode_rename 死锁）。 */
    static void moveEntryNoSymlinkRename(File src, File dst, boolean replaceExisting) throws IOException {
        DevkitRelocIo.moveEntryNoSymlinkRename(src, dst, replaceExisting);
    }

    static boolean tryMoveEntryNoSymlinkRename(File src, File dst) {
        try { DevkitRelocIo.moveEntryNoSymlinkRename(src, dst, false); return true; } catch (IOException e) { return false; }
    }

    /** 先删后建软链：严禁对软链调用 renameTo/rename，避免魅族 Flyme 内核 bb_inode_rename 触发 D 状态自锁。 */
    static void replaceSymlinkSafe(File link, String target) throws IOException {
        File parent = link.getParentFile();
        if (parent != null) parent.mkdirs();
        Path lp = link.toPath();
        Files.deleteIfExists(lp);
        Files.createSymbolicLink(lp, Paths.get(target));
    }
}
