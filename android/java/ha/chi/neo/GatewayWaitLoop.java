package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 网关启动等待循环与工具包跨包迁移进度桥（从 MainActivity / GatewayService 拆出，纯逻辑可单测）：
 * 1) 联网取回网关运行库（gwFetchStep != null && !migrating）期间暂停 60s 超时并展示下载进度；
 * 2) 跨包工具包迁移（GatewayService.migratingDevkit）期间暂停/重置 60s 超时、透传实时文件进度，
 *    并附加 10 分钟总时长上限 + 90 秒心跳停滞上限，防止真正卡死时无限等待；
 * 3) 迁移结束后恢复 60s 超时用于等待 Node/网关就绪。
 */
final class GatewayWaitLoop {
    private GatewayWaitLoop() {}

    static final long WAIT_GATEWAY_TIMEOUT_MS = 60_000L;
    static final long WAIT_MIGRATE_MAX_MS = 10 * 60_000L;
    static final long WAIT_MIGRATE_STALE_MS = 90_000L;
    private static final long NOTIFY_MIN_INTERVAL_MS = 500L;
    static final int WAIT_READY = 1, WAIT_BLOCKED = 2, WAIT_DESTROYED = 3, WAIT_TIMEOUT = 4;

    private static final Object MIGRATE_LOCK = new Object();
    private static boolean migrationActive;
    private static Thread migrationThread;

    @FunctionalInterface
    interface MigrationRunner {
        boolean run(DevkitCrossPkgRelocator.ProgressListener listener) throws IOException;
    }

    /** 协作等待在途跨包迁移退出（供 GatewayService.pause(true) / killGateway / 停机链路调用，避免与 swapIn 并发读写 env.usr）。 */
    static boolean awaitMigrationExit(long timeoutMs) {
        long deadlineNs = System.nanoTime() + Math.max(0L, timeoutMs) * 1_000_000L;
        synchronized (MIGRATE_LOCK) {
            if (Thread.currentThread() == migrationThread) return !migrationActive;
            while (migrationActive) {
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) return false;
                long ms = remNs / 1_000_000L;
                int ns = (int) (remNs % 1_000_000L);
                try { MIGRATE_LOCK.wait(ms, ns); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return !migrationActive; }
            }
            return true;
        }
    }

    static String formatMigrationStep(int processed, int total) {
        if (total > 0 && processed > 0 && processed <= total) {
            return Tr.f("正在适配本地工具包路径… ({0}/{1})", processed, total);
        }
        if (processed > 0) {
            return Tr.f("正在适配本地工具包路径… (已处理 {0} 个文件)", processed);
        }
        return Tr.t("正在适配本地工具包路径…");
    }

    /** GatewayService 起网关前调用：若需要跨包迁移，维护 migratingDevkit/心跳/gwFetchStep 并在 finally 严格清理。 */
    static boolean runServiceDevkitMigration(
        File dataDir, File usrDir, File homeDir, String appPkg, LongSupplier clockMs, Consumer<String> onNotify
    ) throws IOException {
        return runServiceDevkitMigration(dataDir, usrDir, homeDir, appPkg, clockMs, null, onNotify);
    }

    static boolean runServiceDevkitMigration(
        File dataDir, File usrDir, File homeDir, String appPkg, LongSupplier clockMs, BooleanSupplier shouldCancel, Consumer<String> onNotify
    ) throws IOException {
        if (shouldCancel != null && shouldCancel.getAsBoolean()) return false;
        if (!DevkitCrossPkgRelocator.needsMigration(usrDir, appPkg)) {
            return DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, appPkg, null, shouldCancel);
        }
        return runServiceDevkitMigrationTask(true, clockMs, shouldCancel, onNotify,
            listener -> DevkitCrossPkgRelocator.migrateExistingInstall(dataDir, usrDir, homeDir, appPkg, listener, shouldCancel));
    }

    static boolean runServiceDevkitMigrationTask(
        boolean needed, LongSupplier clockMs, Consumer<String> onNotify, MigrationRunner task
    ) throws IOException {
        return runServiceDevkitMigrationTask(needed, clockMs, null, onNotify, task);
    }

    static boolean runServiceDevkitMigrationTask(
        boolean needed, LongSupplier clockMs, BooleanSupplier shouldCancel, Consumer<String> onNotify, MigrationRunner task
    ) throws IOException {
        if (!needed) return task.run(null);
        if (shouldCancel != null && shouldCancel.getAsBoolean()) return false;
        synchronized (MIGRATE_LOCK) {
            migrationActive = true;
            migrationThread = Thread.currentThread();
        }
        // 写入顺序与读侧（mig1 -> step -> mig2）配对：先立心跳与 migrating=true，再发布 gwFetchStep；
        // finally 内先清 gwFetchStep，最后清 migrating=false 并唤醒 awaitMigrationExit，保证绝不把迁移文案误判成联网取运行库。
        long startMs = clockMs.getAsLong();
        final long[] lastNotifyMs = { startMs };
        GatewayService.devkitMigrateHeartbeatMs = startMs;
        GatewayService.migratingDevkit = true;
        String init = Tr.t("正在适配本地工具包路径…");
        GatewayService.gwFetchStep = init;
        if (onNotify != null && (shouldCancel == null || !shouldCancel.getAsBoolean())) onNotify.accept(init);
        try {
            return task.run((processed, total, rewritten) -> {
                long now = clockMs.getAsLong();
                GatewayService.devkitMigrateHeartbeatMs = now;
                String msg = formatMigrationStep(processed, total);
                GatewayService.gwFetchStep = msg;
                boolean cancelled = shouldCancel != null && shouldCancel.getAsBoolean();
                if (!cancelled && onNotify != null && now - lastNotifyMs[0] >= NOTIFY_MIN_INTERVAL_MS) {
                    lastNotifyMs[0] = now;
                    onNotify.accept(msg);
                }
            });
        } finally {
            GatewayService.gwFetchStep = null;
            GatewayService.devkitMigrateHeartbeatMs = 0L;
            GatewayService.migratingDevkit = false;
            synchronized (MIGRATE_LOCK) {
                migrationActive = false;
                migrationThread = null;
                MIGRATE_LOCK.notifyAll();
            }
        }
    }

    static int run(
        boolean show,
        LongSupplier clockMs,
        BooleanSupplier destroyed,
        BooleanSupplier pingOk,
        Supplier<String> blockedReason,
        BooleanSupplier migrating,
        LongSupplier migrateHeartbeatMs,
        Supplier<String> fetchStep,
        LongSupplier fetchDone,
        LongSupplier fetchTotal,
        Consumer<String> onSay,
        BiConsumer<Long, Long> onProgress,
        Runnable onSleep
    ) throws InterruptedException {
        String shown = null;
        boolean shownFetchIntro = false;
        boolean wasMigrating = false;
        long elapsedMs = 0L;
        long migrateElapsedMs = 0L;
        long lastTick = clockMs.getAsLong();

        while (true) {
            if (destroyed.getAsBoolean()) return WAIT_DESTROYED;
            if (blockedReason.get() != null) return WAIT_BLOCKED;
            if (pingOk.getAsBoolean()) return WAIT_READY;

            long now = clockMs.getAsLong();
            long dt = Math.max(0L, now - lastTick);
            lastTick = now;

            boolean mig1 = migrating != null && migrating.getAsBoolean();
            String st = fetchStep.get();
            boolean mig2 = migrating != null && migrating.getAsBoolean();
            boolean isMigrating = mig1 || mig2;

            if (isMigrating) {
                wasMigrating = true;
                migrateElapsedMs += dt;
                long hb = migrateHeartbeatMs != null ? migrateHeartbeatMs.getAsLong() : 0L;
                boolean hbStale = hb > 0L && now - hb >= WAIT_MIGRATE_STALE_MS;
                if (migrateElapsedMs >= WAIT_MIGRATE_MAX_MS || hbStale) return WAIT_TIMEOUT;
                elapsedMs = 0L;
                if (show) {
                    String msg = (st != null && !st.isEmpty()) ? st : Tr.t("正在适配本地工具包路径…");
                    if (!msg.equals(shown)) {
                        onSay.accept(msg);
                        shown = msg;
                    }
                }
            } else {
                boolean justFinishedMigration = wasMigrating;
                if (wasMigrating) {
                    wasMigrating = false;
                    elapsedMs = 0L;
                    if (show && st == null) {
                        String waitMsg = Tr.t("等待网关…");
                        if (!waitMsg.equals(shown)) {
                            onSay.accept(waitMsg);
                            shown = waitMsg;
                        }
                    }
                }
                if (st == null) {
                    if (!justFinishedMigration) elapsedMs += dt;
                } else if (show) {
                    if (!st.equals(shown)) {
                        if (!shownFetchIntro) {
                            onSay.accept(Tr.t("网关自己的运行库和安装包对不上，正在联网取回（下载断了会接着下，请别关掉应用）"));
                            shownFetchIntro = true;
                        }
                        onSay.accept(st);
                        shown = st;
                    }
                    long d = fetchDone.getAsLong(), t = fetchTotal.getAsLong();
                    if (t > 0) onProgress.accept(d, t);
                }
            }

            if (destroyed.getAsBoolean()) return WAIT_DESTROYED;
            if (blockedReason.get() != null) return WAIT_BLOCKED;
            if (elapsedMs >= WAIT_GATEWAY_TIMEOUT_MS) return WAIT_TIMEOUT;
            onSleep.run();
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("wait interrupted");
        }
    }
}
