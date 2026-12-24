package ha.chi.neo;

import android.os.StatFs;
import ha.chi.neo.ui.model.MiniJson;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * S1 跨进程单一安装协调器与空间预检（Java 侧）：
 *   - 稳定 FileChannel FileLock 锁住 .codnexture/state/install.lock（永不删除锁文件、绝不按 120s 年龄抢锁）；
 *   - 锁记录带唯一 token 与持有者 PID/procStartTime，迟到释放句柄通过 token 围栏拒绝覆盖新持有者；
 *   - statfs 增量空间预检（zst 增量 + 解压后体积 + 元数据 + 安全余量），空间不足时提前拒绝且绝不删旧代。
 */
final class CodexInstallCoordinator {
    static final long METADATA_OVERHEAD_BYTES = 2L << 20;
    static final long SAFETY_RESERVE_MIN_BYTES = 32L << 20;

    private static final Map<String, Object> PATH_MONITORS = new ConcurrentHashMap<>();
    private static final Map<String, LockLease> ACTIVE_LEASES = new ConcurrentHashMap<>();

    private CodexInstallCoordinator() {}

    record SpaceCheckResult(
        boolean ok,
        long requiredBytes,
        long availableBytes,
        long deficitBytes
    ) {}

    static final class LockLease implements AutoCloseable {
        private final String canonicalKey;
        private final File lockFile;
        private final File gateDir;
        private final FileChannel flockChannel;
        private final FileLock fileLock;
        private final String operationId;
        private final String targetKey;
        private final String token;
        private final long holderPid;
        private final long acquiredAt;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private LockLease(
            String canonicalKey,
            File lockFile,
            File gateDir,
            FileChannel flockChannel,
            FileLock fileLock,
            String operationId,
            String targetKey,
            String token,
            long holderPid,
            long acquiredAt
        ) {
            this.canonicalKey = canonicalKey;
            this.lockFile = lockFile;
            this.gateDir = gateDir;
            this.flockChannel = flockChannel;
            this.fileLock = fileLock;
            this.operationId = operationId;
            this.targetKey = targetKey;
            this.token = token;
            this.holderPid = holderPid;
            this.acquiredAt = acquiredAt;
        }

        String operationId() { return operationId; }
        String targetKey() { return targetKey; }
        String token() { return token; }
        long holderPid() { return holderPid; }
        long acquiredAt() { return acquiredAt; }
        File lockFile() { return lockFile; }
        boolean isHeld() { return !closed.get(); }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            Object monitor = PATH_MONITORS.computeIfAbsent(canonicalKey, k -> new Object());
            synchronized (monitor) {
                boolean gateHeld = false;
                try {
                    gateHeld = tryAcquireGateDir(gateDir);
                    try (FileChannel ch = FileChannel.open(
                        lockFile.toPath(),
                        StandardOpenOption.CREATE,
                        StandardOpenOption.READ,
                        StandardOpenOption.WRITE
                    )) {
                        Map<String, Object> cur = readChannelJson(ch);
                        String curToken = cur != null ? MiniJson.str(cur, "token", "") : "";
                        if (token.equals(curToken)) {
                            String releasedJson = "{\"active\":false,\"holderPid\":0,\"ownerStartTime\":\"\""
                                + ",\"operationId\":" + CodexGenerationStore.jsonStr(operationId)
                                + ",\"targetKey\":" + CodexGenerationStore.jsonStr(targetKey)
                                + ",\"token\":" + CodexGenerationStore.jsonStr(token)
                                + ",\"releasedAt\":" + System.currentTimeMillis() + "}\n";
                            writeChannelSynced(ch, releasedJson.getBytes(StandardCharsets.UTF_8));
                        }
                    }
                } catch (IOException ignored) {
                    /* 释放锁写入状态失败时不阻止释放底层文件锁 */
                } finally {
                    if (gateHeld) releaseGateDir(gateDir);
                    ACTIVE_LEASES.remove(canonicalKey, this);
                    releaseQuietly(fileLock);
                    closeQuietly(flockChannel);
                }
            }
        }
    }

    static LockLease acquireFileLock(File home, String operationId, String targetKey) throws IOException {
        return acquireFileLock(home, operationId, targetKey, System.currentTimeMillis());
    }

    /**
     * 获取跨端稳定文件锁（state/install.lock + .gate + .flock sidecar）：
     * 严禁按锁年龄（如 >120s）强抢锁，仅依赖 OS FileLock、.gate 互斥与存活进程检查。
     * 返回 null 表示锁已被另一操作（Java 或 Node）持有（busy）。
     */
    static LockLease acquireFileLock(File home, String operationId, String targetKey, long acquiredAtMs) throws IOException {
        if (home == null) throw new IOException("home directory missing");
        File stateDir = CodexGenerationStore.stateDir(home);
        if (!stateDir.isDirectory() && !stateDir.mkdirs()) throw new IOException("mkdir state dir failed");
        File lockFile = CodexGenerationStore.installLockFile(home);
        File gateDir = new File(lockFile.getPath() + ".gate");
        File flockFile = new File(lockFile.getPath() + ".flock");
        String key = lockFile.getCanonicalPath();
        Object monitor = PATH_MONITORS.computeIfAbsent(key, k -> new Object());
        synchronized (monitor) {
            LockLease existing = ACTIVE_LEASES.get(key);
            if (existing != null && existing.isHeld()) {
                return null;
            }
            if (!tryAcquireGateDir(gateDir)) {
                return null;
            }
            FileChannel flockCh = null;
            FileLock fl = null;
            try {
                flockCh = FileChannel.open(
                    flockFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
                );
                try {
                    fl = flockCh.tryLock();
                } catch (OverlappingFileLockException busy) {
                    closeQuietly(flockCh);
                    return null;
                }
                if (fl == null) {
                    closeQuietly(flockCh);
                    return null;
                }
                try (FileChannel ch = FileChannel.open(
                    lockFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
                )) {
                    long myPid = CodexGenerationIo.currentPid();
                    Map<String, Object> prev = readChannelJson(ch);
                    if (prev != null && Boolean.TRUE.equals(prev.get("active"))) {
                        long holderPid = MiniJson.numLong(prev, "holderPid", 0L);
                        String holderStart = MiniJson.str(prev, "ownerStartTime", "");
                        if (holderStart.isEmpty()) holderStart = MiniJson.str(prev, "holderStartTime", "");
                        if (holderStart.isEmpty()) holderStart = MiniJson.str(prev, "procStartTime", "");
                        String coordinator = MiniJson.str(prev, "coordinator", "");
                        if (holderPid > 0L && (holderPid != myPid || "node".equals(coordinator))
                                && CodexGenerationStore.isPidAlive(holderPid, holderStart)) {
                            releaseQuietly(fl);
                            closeQuietly(flockCh);
                            return null;
                        }
                    }
                    String opId = (operationId == null || operationId.isBlank()) ? ("op-" + UUID.randomUUID()) : operationId.trim();
                    String target = targetKey == null ? "" : targetKey.trim();
                    String token = UUID.randomUUID().toString();
                    String ownerStart = CodexGenerationStore.readProcStartTime(myPid);
                    String payload = "{\"active\":true,\"holderPid\":" + myPid
                        + ",\"ownerStartTime\":" + CodexGenerationStore.jsonStr(ownerStart)
                        + ",\"operationId\":" + CodexGenerationStore.jsonStr(opId)
                        + ",\"targetKey\":" + CodexGenerationStore.jsonStr(target)
                        + ",\"token\":" + CodexGenerationStore.jsonStr(token)
                        + ",\"acquiredAt\":" + acquiredAtMs
                        + ",\"coordinator\":\"java\"}\n";
                    writeChannelSynced(ch, payload.getBytes(StandardCharsets.UTF_8));
                    LockLease lease = new LockLease(key, lockFile, gateDir, flockCh, fl, opId, target, token, myPid, acquiredAtMs);
                    ACTIVE_LEASES.put(key, lease);
                    return lease;
                }
            } catch (IOException e) {
                releaseQuietly(fl);
                closeQuietly(flockCh);
                throw e;
            } finally {
                releaseGateDir(gateDir);
            }
        }
    }

    private static boolean tryAcquireGateDir(File gateDir) {
        Path p = gateDir.toPath();
        for (int i = 0; i < 40; i++) {
            try {
                Files.createDirectory(p);
                return true;
            } catch (FileAlreadyExistsException exists) {
                try {
                    long mtime = Files.getLastModifiedTime(p).toMillis();
                    if (System.currentTimeMillis() - mtime > 10_000L) Files.deleteIfExists(p);
                } catch (IOException ignored) { /* 门锁竞争忽略 */ }
            } catch (IOException e) {
                return false;
            }
        }
        return false;
    }

    private static void releaseGateDir(File gateDir) {
        try { Files.deleteIfExists(gateDir.toPath()); } catch (IOException ignored) { /* 释放门锁忽略 */ }
    }

    /** 估算新代安装所需增量磁盘空间：未下载 zst 残余 + 解压后体积 + 元数据 + 至少 32MB 或 10% 安全余量。 */
    static long estimateRequiredBytes(long sizeZst, long sizeBin, long reusablePartBytes) {
        long zstNeed = Math.max(0L, Math.max(0L, sizeZst) - Math.max(0L, reusablePartBytes));
        long binNeed = Math.max(0L, sizeBin);
        long reserve = Math.max(SAFETY_RESERVE_MIN_BYTES, Math.round((zstNeed + binNeed) * 0.10d));
        return zstNeed + binNeed + METADATA_OVERHEAD_BYTES + reserve;
    }

    static SpaceCheckResult checkSpace(long availableBytes, long sizeZst, long sizeBin, long reusablePartBytes) {
        long avail = Math.max(0L, availableBytes);
        long req = estimateRequiredBytes(sizeZst, sizeBin, reusablePartBytes);
        long deficit = avail >= req ? 0L : (req - avail);
        return new SpaceCheckResult(avail >= req, req, avail, deficit);
    }

    static SpaceCheckResult preflightSpace(File targetDir, long sizeZst, long sizeBin, long reusablePartBytes) {
        long avail = availableBytesFor(targetDir);
        return checkSpace(avail, sizeZst, sizeBin, reusablePartBytes);
    }

    static long availableBytesFor(File targetDir) {
        File probe = targetDir;
        while (probe != null && !probe.exists()) probe = probe.getParentFile();
        if (probe == null) return 0L;
        try {
            return new StatFs(probe.getAbsolutePath()).getAvailableBytes();
        } catch (Throwable stubOrErr) {
            return probe.getUsableSpace();
        }
    }

    private static Map<String, Object> readChannelJson(FileChannel ch) throws IOException {
        long sz = ch.size();
        if (sz <= 0L || sz > 65536L) return null;
        ByteBuffer buf = ByteBuffer.allocate((int) sz);
        ch.position(0L);
        while (buf.hasRemaining()) {
            if (ch.read(buf) <= 0) break;
        }
        try {
            return MiniJson.asObj(MiniJson.parse(new String(buf.array(), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeChannelSynced(FileChannel ch, byte[] bytes) throws IOException {
        ch.position(0L);
        ch.truncate(0L);
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) ch.write(buf);
        ch.force(true);
    }

    private static void releaseQuietly(FileLock fl) {
        if (fl != null) {
            try { fl.release(); } catch (IOException ignored) { /* 忽略释放异常 */ }
        }
    }

    private static void closeQuietly(FileChannel ch) {
        if (ch != null) {
            try { ch.close(); } catch (IOException ignored) { /* 忽略关闭异常 */ }
        }
    }
}
