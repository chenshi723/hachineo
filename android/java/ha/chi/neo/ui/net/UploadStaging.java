package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * ui/net 共享的上传暂存文件生命周期与空间/限额/取消守卫（R-128）：
 * 仅负责 upload_tmp 过期分片清理、目录准备、空间余量校验、限额/取消/中断判定与 AutoCloseable 回收，
 * 不统一各调用方的源读取算法、SHA-256 计算、传输方式与结果交接时点。
 */
final class UploadStaging {
    static final String SPOOL_SUBDIR = "upload_tmp";
    static final long DEFAULT_STALE_AGE_MS = 2L * 3600L * 1000L;
    static final long DEFAULT_SPACE_CHECK_STEP_BYTES = 16L << 20;
    static final int DEFAULT_BUF_BYTES = 64 * 1024;

    enum FailureKind {
        MKDIR_FAILED,
        LOW_SPACE,
        CANCELLED,
        SIZE_EXCEEDED
    }

    interface ErrorMapper {
        String message(FailureKind kind);
    }

    interface SpaceProbe {
        long usableBytes(File dir);
    }

    interface SourceOpener {
        InputStream open() throws IOException;
    }

    static final class StageException extends IOException {
        final FailureKind kind;

        StageException(FailureKind kind, String message) {
            super(message == null || message.isEmpty() ? kind.name() : message);
            this.kind = kind;
        }
    }

    record Budget(String prefix, long maxBytes, long headroomBytes, long spaceCheckStepBytes, long staleAgeMs) {
        Budget {
            prefix = prefix == null ? "" : prefix;
            maxBytes = Math.max(0L, maxBytes);
            headroomBytes = Math.max(0L, headroomBytes);
            spaceCheckStepBytes = Math.max(0L, spaceCheckStepBytes);
            staleAgeMs = staleAgeMs <= 0L ? DEFAULT_STALE_AGE_MS : staleAgeMs;
        }

        static Budget of(String prefix, long maxBytes, long headroomBytes, long spaceCheckStepBytes) {
            return new Budget(prefix, maxBytes, headroomBytes, spaceCheckStepBytes, DEFAULT_STALE_AGE_MS);
        }
    }

    private UploadStaging() {}

    static File spoolDirOf(Context ctx) {
        if (ctx == null) return null;
        File cacheDir = ctx.getCacheDir();
        return cacheDir == null ? null : new File(cacheDir, SPOOL_SUBDIR);
    }

    static ErrorMapper defaultErrors(String sizeExceededMessage) {
        return kind -> switch (kind) {
            case MKDIR_FAILED -> NativeHostBridge.t("建不了暂存目录");
            case LOW_SPACE -> NativeHostBridge.t("存储空间不够了");
            case CANCELLED -> NativeHostBridge.t("已取消");
            case SIZE_EXCEEDED -> (sizeExceededMessage == null || sizeExceededMessage.isEmpty())
                ? NativeHostBridge.t("操作失败")
                : sizeExceededMessage;
        };
    }

    static void cleanStaleParts(File spoolDir, String prefix, long nowMs, long staleAgeMs) {
        if (spoolDir == null || !spoolDir.isDirectory()) return;
        File[] files = spoolDir.listFiles();
        if (files == null) return;
        String safePrefix = prefix == null ? "" : prefix;
        long age = staleAgeMs <= 0L ? DEFAULT_STALE_AGE_MS : staleAgeMs;
        long cutoff = nowMs - age;
        for (File f : files) {
            if (f != null && f.isFile()
                && f.getName().startsWith(safePrefix)
                && f.getName().endsWith(".part")
                && f.lastModified() < cutoff) {
                if (!f.delete()) { /* 忽略清理过期上传暂存分片失败 */ }
            }
        }
    }

    record Env(SpaceProbe spaceProbe, BooleanSupplier cancelled, LongSupplier clock) {
        static final Env DEFAULT = new Env(File::getUsableSpace, () -> false, System::currentTimeMillis);

        Env {
            spaceProbe = spaceProbe == null ? File::getUsableSpace : spaceProbe;
            cancelled = cancelled == null ? () -> false : cancelled;
            clock = clock == null ? System::currentTimeMillis : clock;
        }
    }

    static Stage open(File spoolDir, Budget budget, ErrorMapper errors) throws StageException {
        return open(spoolDir, budget, errors, Env.DEFAULT);
    }

    static Stage open(File spoolDir, Budget budget, ErrorMapper errors, Env env) throws StageException {
        Env e = env == null ? Env.DEFAULT : env;
        return open(spoolDir, budget, errors, e.spaceProbe(), e.cancelled(), e.clock());
    }

    static Stage open(
        File spoolDir,
        Budget budget,
        ErrorMapper errors,
        SpaceProbe spaceProbe,
        BooleanSupplier cancelled,
        LongSupplier clock
    ) throws StageException {
        Budget b = budget == null ? Budget.of("", 0L, 0L, 0L) : budget;
        ErrorMapper errMap = errors == null ? defaultErrors("") : errors;
        SpaceProbe probe = spaceProbe == null ? File::getUsableSpace : spaceProbe;
        BooleanSupplier cancelCheck = cancelled == null ? () -> false : cancelled;
        long nowMs = clock == null ? System.currentTimeMillis() : clock.getAsLong();

        if (cancelCheck.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new StageException(FailureKind.CANCELLED, errMap.message(FailureKind.CANCELLED));
        }
        if (spoolDir == null) {
            throw new StageException(FailureKind.MKDIR_FAILED, errMap.message(FailureKind.MKDIR_FAILED));
        }
        cleanStaleParts(spoolDir, b.prefix(), nowMs, b.staleAgeMs());
        if (!spoolDir.isDirectory() && !spoolDir.mkdirs()) {
            throw new StageException(FailureKind.MKDIR_FAILED, errMap.message(FailureKind.MKDIR_FAILED));
        }
        if (b.headroomBytes() > 0L && probe.usableBytes(spoolDir) < b.headroomBytes()) {
            throw new StageException(FailureKind.LOW_SPACE, errMap.message(FailureKind.LOW_SPACE));
        }
        String name = b.prefix() + nowMs + "_" + UUID.randomUUID().toString().substring(0, 8) + ".part";
        return new Stage(spoolDir, new File(spoolDir, name), b, errMap, probe, cancelCheck);
    }

    static final class Stage implements AutoCloseable {
        private final File spoolDir;
        private final File file;
        private final Budget budget;
        private final ErrorMapper errors;
        private final SpaceProbe spaceProbe;
        private final BooleanSupplier cancelled;
        private long nextSpaceCheck;
        private boolean closed;

        private Stage(
            File spoolDir,
            File file,
            Budget budget,
            ErrorMapper errors,
            SpaceProbe spaceProbe,
            BooleanSupplier cancelled
        ) {
            this.spoolDir = spoolDir;
            this.file = file;
            this.budget = budget;
            this.errors = errors;
            this.spaceProbe = spaceProbe;
            this.cancelled = cancelled;
            this.nextSpaceCheck = budget.spaceCheckStepBytes();
        }

        File file() { return file; }
        File spoolDir() { return spoolDir; }
        Budget budget() { return budget; }
        boolean isClosed() { return closed; }

        void checkActive() throws StageException {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw fail(FailureKind.CANCELLED);
            }
        }

        void checkBeforeWrite(long writtenSoFar, int chunkBytes) throws StageException {
            checkActive();
            if (chunkBytes > budget.maxBytes() - writtenSoFar) {
                throw fail(FailureKind.SIZE_EXCEEDED);
            }
        }

        void checkAfterWrite(long totalWritten) throws StageException {
            checkActive();
            long step = budget.spaceCheckStepBytes();
            if (step > 0L && budget.headroomBytes() > 0L && totalWritten >= nextSpaceCheck) {
                nextSpaceCheck = totalWritten + step;
                if (spaceProbe.usableBytes(spoolDir) < budget.headroomBytes()) {
                    throw fail(FailureKind.LOW_SPACE);
                }
            }
        }

        boolean cleanup() {
            if (!file.exists()) return true;
            if (!file.delete()) { /* 忽略清理上传暂存分片失败 */ }
            return !file.exists();
        }

        @Override
        public void close() {
            closed = true;
            cleanup();
        }

        private StageException fail(FailureKind kind) {
            return new StageException(kind, errors.message(kind));
        }
    }
}
