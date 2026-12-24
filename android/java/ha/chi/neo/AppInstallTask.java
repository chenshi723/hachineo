package ha.chi.neo;

import java.io.File;

/**
 * APK 更新的不可变安装任务快照与执行器契约（对应 DevkitPlan）：
 * 在 Updater 短锁内统一认领生成后，锁外验签/哈希与提交前代次校验均只读此快照，
 * 杜绝自动静默安装、手动安装与方案切换并发时读取中途被改写的可变字段。
 */
final class AppInstallTask {
    enum ClaimStatus { CLAIMED, DEFERRED, ALREADY_IN_FLIGHT, NOT_READY, BLOCKED, MISSING_FILE }

    final long gen;
    final String taskId;
    final File file;
    final String sha;
    final String latest;
    final String flavor;
    final boolean user;
    final boolean forceSystem;

    AppInstallTask(long gen, String taskId, File file, String sha, String latest, String flavor, boolean user, boolean forceSystem) {
        this.gen = gen;
        this.taskId = taskId;
        this.file = file;
        this.sha = sha;
        this.latest = latest;
        this.flavor = flavor;
        this.user = user;
        this.forceSystem = forceSystem;
    }

    static final class ClaimResult {
        final ClaimStatus status;
        final AppInstallTask task;
        final String error;

        ClaimResult(ClaimStatus status, AppInstallTask task, String error) {
            this.status = status;
            this.task = task;
            this.error = error;
        }
    }

    /** 锁外耗时校验与实际安装的执行器抽象：生产走真实 Android/Shizuku 实现，单测可注入同步栅栏实测并发竞态。 */
    interface Executor {
        void verifySigner(Updater u, AppInstallTask task) throws Exception;
        String computeSha256(File file) throws Exception;
        boolean canSilentInstall(Updater u);
        boolean isAppForeground();
        void pauseGateway(boolean pause);
        String pipeInstall(File file, boolean fg, String latest);
        void systemInstall(Updater u, AppInstallTask task) throws Exception;
        void notifyReady(Updater u);
        void triggerCheckAsync(Updater u, boolean manual);
    }

    static final Executor DEFAULT_EXECUTOR = new Executor() {
        @Override public void verifySigner(Updater u, AppInstallTask task) throws Exception { UpdaterAppFlow.checkApkSigner(u, task.file, task.flavor); }
        @Override public String computeSha256(File file) throws Exception { return Installer.sha256(file); }
        @Override public boolean canSilentInstall(Updater u) { return Priv.verified() && !Updater.gatewayBusy(); }
        @Override public boolean isAppForeground() { return MainActivity.appForeground(); }
        @Override public void pauseGateway(boolean pause) { GatewayService.pause(pause); }
        @Override public String pipeInstall(File file, boolean fg, String latest) { return Priv.pipeInstall(file, fg, latest); }
        @Override public void systemInstall(Updater u, AppInstallTask task) throws Exception { Apk.install(u.ctx, task.file, "app"); }
        @Override public void notifyReady(Updater u) { UpdaterAppFlow.notifyReady(u, u.app); }
        @Override public void triggerCheckAsync(Updater u, boolean manual) { u.checkAsync(manual); }
    };

    static String devkitBusyMessage(Updater u) {
        return "installing".equals(u.devkit.state)
            ? Tr.t("等开发工具包装完再装，免得把它打断")
            : Tr.t("等开发工具包下完再装，免得把它打断");
    }

    /** 在宿主短锁内统一认领 APK 待装任务，生成不可变安装快照（自动静默与手动安装共享唯一认领入口）。 */
    static ClaimResult claimLocked(Updater u, boolean user) {
        Updater.requireLock(u);
        if (u.isAppUpdateBlocked()) return new ClaimResult(ClaimStatus.BLOCKED, null, Tr.t("已是最新"));
        if ("downloading".equals(u.app.state) || "installing".equals(u.app.state) || !u.appInstallTaskId.isEmpty()) {
            return new ClaimResult(ClaimStatus.ALREADY_IN_FLIGHT, null, Tr.t("进行中"));
        }
        if (!"ready".equals(u.app.state)) return new ClaimResult(ClaimStatus.NOT_READY, null, null);
        if (u.devkitMoving()) {
            u.appWaiting = true;
            u.appWaitingUser |= user;
            u.app.set("ready", devkitBusyMessage(u));
            return new ClaimResult(ClaimStatus.DEFERRED, null, u.app.message);
        }
        if (u.app.file == null) {
            String err = Tr.t("安装包不见了，重新检查更新");
            u.app.set("error", err);
            return new ClaimResult(ClaimStatus.MISSING_FILE, null, err);
        }
        long gen = ++u.appInstallGen;
        String taskId = "app-install-" + gen;
        u.appInstallTaskId = taskId;
        u.appWaiting = false;
        u.appWaitingUser = false;
        AppInstallTask task = new AppInstallTask(gen, taskId, u.app.file, u.app.sha, u.app.latest, u.wantFlavor(), user, u.app.silentFail);
        u.app.set("installing", "");
        return new ClaimResult(ClaimStatus.CLAIMED, task, null);
    }

    /** 校验快照是否仍对应当前有效认领（代次、任务身份、方案与目标文件全一致）。 */
    static boolean isCurrentLocked(Updater u, AppInstallTask task) {
        Updater.requireLock(u);
        return task != null
            && !u.isAppUpdateBlocked()
            && task.gen == u.appInstallGen
            && task.taskId.equals(u.appInstallTaskId)
            && "installing".equals(u.app.state)
            && task.flavor.equals(u.wantFlavor())
            && task.file.equals(u.app.file);
    }

    /** 释放已被方案切换等操作作废的旧认领，清理不再匹配的旧文件并复位状态。 */
    static void releaseStaleClaimLocked(Updater u, AppInstallTask task) {
        Updater.requireLock(u);
        if (task == null || !task.taskId.equals(u.appInstallTaskId)) return;
        u.appInstallTaskId = "";
        if ("installing".equals(u.app.state)) {
            if (task.file != null && !task.file.getName().endsWith("-" + u.wantFlavor() + ".apk")) {
                task.file.delete();
                if (task.file.equals(u.app.file)) { u.app.file = null; u.app.url = null; }
                u.prefs().edit().remove("appStaged").apply();
            }
            u.app.set("unknown", "");
        }
    }
}
