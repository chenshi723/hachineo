package ha.chi.neo;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.StatFs;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.json.JSONObject;

/**
 * Updater 的应用本体（APK）更新、通用下载调度、签名/方案核验与就绪通知协作者。
 * 并发状态切换统一以 Updater 实例为监视器（synchronized (u)），避免与 Devkit 替换交错。
 */
final class UpdaterAppFlow {
    private UpdaterAppFlow() {}

    /** 上次下好、还没装的 APK：通知能活过进程，用户点通知冷启动时不能因为内存状态没了就拒绝安装（#123-2） */
    static void restoreStagedApp(Updater u, boolean appBlocked) {
        try {
            JSONObject st = new JSONObject(u.prefs().getString("appStaged", "{}"));
            File f = new File(st.optString("file", "/nonexistent"));
            String latest = st.optString("latest", ""), url = st.optString("url", "");
            long size = st.optLong("size");
            String sha = st.optString("sha256", "");
            String flavor = st.optString("flavor", "");
            int vc = latest.isEmpty() || u.app.current.isEmpty() ? -1 : Updater.cmpVer(latest, u.app.current);
            boolean swap = vc == 0 && !flavor.equals(u.flavor());
            if (!appBlocked && f.isFile() && size > 0 && f.length() == size && Updater.hasZipHeader(f)
                && !url.isEmpty() && UpdaterVersionHelper.isSha(sha)
                && flavor.equals(u.wantFlavor()) && (vc > 0 || swap)) {
                synchronized (u) {
                    u.appInstallGen++;
                    u.appInstallTaskId = "";
                    u.app.file = f;
                    u.app.size = size;
                    u.app.url = url;
                    u.app.sha = sha;
                    u.app.latest = latest;
                    u.app.set("ready", "");
                }
            } else {
                // 文件没了 / 已经装上 / 方案或版本对不上了 / 当前构建屏蔽 APK 自更新：这份待装记录留着也没用
                f.delete();
                u.prefs().edit().remove("appStaged").apply();
            }
        } catch (Exception ignored) {
            /* 旧暂存记录解析失败时忽略，后续检查重新拉取 */
        }
    }

    /** 以前下的安装包：除了眼下待装的那份，一律删掉。装完靠 MY_PACKAGE_REPLACED 清，可国产 ROM 常拦这条广播，
     *  群友 11-08：updates/ 里攒了 0.3.16 到 0.6.7 五个旧包 74 MB。只认 .apk（和下载中途的 .apk.part），工具包的别碰 */
    static void sweepOldApks(Updater u) {
        File[] fs = new File(u.env.files, "updates").listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String n = f.getName();
            if (!f.isFile() || !(n.endsWith(".apk") || n.endsWith(".apk.part"))) continue;
            if (u.app.file != null && (f.equals(u.app.file) || n.equals(u.app.file.getName() + ".part"))) continue;
            if (f.delete()) Log.i(Updater.TAG, "删掉旧安装包 " + n);
        }
    }

    /** 装 28 被系统以 targetSdk 太旧拒掉：记下只能 36，改下 36 那套 */
    static void markOnly36(Updater u, String why) { markOnly36(u, why, null, AppInstallTask.DEFAULT_EXECUTOR); }

    static void markOnly36(Updater u, String why, AppInstallTask task, AppInstallTask.Executor exec) {
        Log.i(Updater.TAG, "系统拒装 targetSdk 28 → 以后只用 36：" + why);
        synchronized (u) {
            u.appInstallGen++;
            if (task == null || task.taskId.equals(u.appInstallTaskId)) u.appInstallTaskId = "";
            u.appRecheckAfterInFlight = false;
            u.prefs().edit().putString("only36", why.length() > 200 ? why.substring(0, 200) : why).apply();
            u.prefs().edit().remove("appStaged").apply();
            if (task != null && task.file != null) task.file.delete();
            if (u.app.file != null) u.app.file.delete();
            u.app.file = null;
            u.app.url = null;
            u.app.set("unknown", "");
        }
        exec.triggerCheckAsync(u, false);
    }

    /** 已在 Updater.setFlavor 持锁并完成 appUpdateBlocked 守卫后的切换逻辑 */
    static String setFlavorLocked(Updater u, String want) { return setFlavorLocked(u, want, AppInstallTask.DEFAULT_EXECUTOR); }

    static String setFlavorLocked(Updater u, String want, AppInstallTask.Executor exec) {
        Updater.requireLock(u);
        if (!want.equals("auto") && !want.equals("28") && !want.equals("36")) return Tr.t("未知的安装包方案");
        if (want.equals("28") && !u.only36().isEmpty()) {
            return Tr.t("这台机器的系统已经不让装 targetSdk 28 的版本，切过去会装不上，所以没有切换。") + "\n" + u.only36();
        }
        if (want.equals(u.flavorPref())) return null;
        u.prefs().edit().putString("flavor", want).apply();
        u.appInstallGen++;
        Log.i(Updater.TAG, "安装包方案 → " + want + "（要下 " + u.wantFlavor() + "，装着 " + u.flavor() + "）");
        // 要的和装着的不一样：在途任务不删其正读文件（05-008），但通过递增 appInstallGen 使其提交前自检作废并补查新方案
        boolean moving = "downloading".equals(u.app.state) || "installing".equals(u.app.state) || !u.appInstallTaskId.isEmpty();
        if (!moving) {
            u.appRecheckAfterInFlight = false;
            if (u.app.file != null && !u.app.file.getName().endsWith("-" + u.wantFlavor() + ".apk")) {
                u.app.file.delete();
                u.app.file = null;
                u.app.url = null;
                u.prefs().edit().remove("appStaged").apply();
            }
            u.app.set("unknown", "");
            exec.triggerCheckAsync(u, true);
        } else {
            u.appRecheckAfterInFlight = true;
        }
        return null;
    }

    static AppInstallTask.ClaimResult claimAppInstallLocked(Updater u, boolean user) { return AppInstallTask.claimLocked(u, user); }
    static boolean isCurrentAppInstallLocked(Updater u, AppInstallTask task) { return AppInstallTask.isCurrentLocked(u, task); }

    /** 已在 Updater.apply 持锁并完成未知项与 appUpdateBlocked 守卫后的派发逻辑 */
    static JSONObject applyLocked(Updater u, Updater.Item it, String id, boolean user, String version) {
        Updater.requireLock(u);
        JSONObject r = new JSONObject();
        try {
            if ("downloading".equals(it.state) || "installing".equals(it.state)
                || (it == u.app && !u.appInstallTaskId.isEmpty())
                || (it == u.devkit && u.devkitMoving())) {
                return r.put("ok", true).put("message", Tr.t("进行中"));
            }
            if (it == u.claude) {
                if (CodexFirstRunHelper.isCodexEngine()) {
                    u.claude.set("installing", "");
                    new Thread(() -> UpdaterClaudeFlow.installClaude(u, "latest"), "upd-claude").start();
                    return r.put("ok", true).put("message", u.claude.current.isEmpty() ? Tr.t("开始安装 Codex CLI") : Tr.t("开始更新 Codex CLI"));
                }
                String ver = version == null ? "" : version.trim();
                if (!ver.isEmpty() && !ver.matches("stable|latest|\\d+\\.\\d+\\.\\d+[\\w.+-]*")) {
                    return r.put("ok", false).put("message", Tr.f("版本号不对：{0}（填 stable、latest 或 2.1.100 这样的版本号）", ver));
                }
                ver = Updater.claudeApplyVer(ver, u.claude.latest, u.env.claudeOff(), u.channel(), u.pinVer());
                if (ver.isEmpty()) {
                    if ("error".equals(u.claude.state)) {
                        u.checkAsync(true);
                        return r.put("ok", true).put("message", Tr.t("正在重新检查更新"));
                    }
                    return r.put("ok", false).put("message", Tr.t("先检查更新"));
                }
                final String v = ver;
                u.claude.set("installing", "");
                new Thread(() -> UpdaterClaudeFlow.installClaude(u, v), "upd-claude").start();
                return r.put("ok", true).put("message", u.claude.current.isEmpty() ? Tr.f("开始安装 Antigravity CLI {0}", v) : Tr.t("开始更新 Antigravity CLI"));
            }
            // 工具包「出错」时的「重试」一律重新检查：清单的签名在检查里核，不能拿出错前留下的地址直接下（审查 A5）
            if (it == u.devkit && "error".equals(it.state)) {
                u.checkAsync(true);
                return r.put("ok", true).put("message", Tr.t("正在重新检查更新"));
            }
            if (it.url == null) {
                // 「出错」时的「重试」：没有待下载的东西（出错的是检查本身），就重新检查一遍
                if ("error".equals(it.state)) {
                    u.checkAsync(true);
                    return r.put("ok", true).put("message", Tr.t("正在重新检查更新"));
                }
                return r.put("ok", false).put("message", Tr.t("没有可用的更新，先检查"));
            }
            if ("ready".equals(it.state)) {
                if (it == u.app) {
                    AppInstallTask.ClaimResult claim = claimAppInstallLocked(u, user);
                    if (claim.status == AppInstallTask.ClaimStatus.CLAIMED) {
                        new Thread(() -> executeAppInstallTask(u, claim.task, AppInstallTask.DEFAULT_EXECUTOR), "upd-install").start();
                        return r.put("ok", true).put("message", Tr.t("正在安装"));
                    }
                    if (claim.status == AppInstallTask.ClaimStatus.DEFERRED || claim.status == AppInstallTask.ClaimStatus.ALREADY_IN_FLIGHT) {
                        return r.put("ok", true).put("message", claim.error != null ? claim.error : Tr.t("进行中"));
                    }
                    return r.put("ok", false).put("message", claim.error != null ? claim.error : Tr.t("安装包不见了，重新检查更新"));
                }
                if (user) {
                    if (u.devkitLaunching) return r.put("ok", true).put("message", Tr.t("进行中"));
                    u.devkitLaunching = true;
                    new Thread(() -> UpdaterDevkitOps.startDevkitApply(u), "upd-devkit").start();
                    return r.put("ok", true).put("message", Tr.t("正在替换开发工具包"));
                }
                return r.put("ok", true).put("message", Tr.t("已下载，等待安装"));
            }
            if (it == u.devkit) { u.devkitVerifyGen++; u.devkitVerifyTaskId = ""; }
            final long dlGen = it == u.app ? ++u.appInstallGen : 0L;
            final String dlFlavor = it == u.app ? u.wantFlavor() : "";
            it.set("downloading", "");
            new Thread(() -> download(u, it, user, dlGen, dlFlavor), "upd-dl-" + id).start();
            return r.put("ok", true).put("message", Tr.t("开始下载"));
        } catch (Exception e) {
            try { r.put("ok", false).put("message", e.getMessage()); } catch (Exception ignored) { /* 写回 JSON 失败忽略 */ }
            return r;
        }
    }

    static void download(Updater u, Updater.Item it, boolean user) {
        long dlGen;
        String dlFlavor;
        synchronized (u) {
            dlGen = it == u.app ? u.appInstallGen : 0L;
            dlFlavor = it == u.app ? u.wantFlavor() : "";
        }
        download(u, it, user, dlGen, dlFlavor);
    }

    static void download(Updater u, Updater.Item it, boolean user, long dlGen, String dlFlavor) {
        String via = null;
        if (it == u.app) { it.silentFail = false; u.prefs().edit().remove("appSilentFail").apply(); } // 新版本重新尝试静默安装
        it.set("downloading", "");
        it.done = 0;
        it.total = it.size;
        File dlFile = it.file;
        String dlSha = it.sha, dlUrl = it.url, dlLatest = it.latest;
        try {
            if (it == u.devkit) {
                long need = DevkitPlan.requiredSpaceBytes(it.size, it.need); // gz + 解出来的新目录（旧目录换名前一直在）+ 余量
                long free = new StatFs(u.env.files.getPath()).getAvailableBytes();
                if (free < need) {
                    throw new IOException(String.format(Locale.ROOT, Tr.t("空间不够：需要约 %.1f GB，只剩 %.1f GB"), need / 1e9, free / 1e9));
                }
            }
            if (it == u.devkit && it.modules != null) downloadModules(u, it);
            else {
                if (it == u.app && !UpdaterVersionHelper.isSha(dlSha)) throw new IOException(Tr.t("安装包没有 sha256 校验值，不下载"));
                Installer ins = u.installer(it);
                ins.download(dlUrl, new String[]{ it.alt, it.alt2 }, dlFile, it.size, dlSha);
                via = ins.lastHost;
            }
            if (it == u.app) {
                checkApkSigner(u, dlFile, dlFlavor);
                AppInstallTask claimed = null;
                boolean needRecheck = false;
                synchronized (u) {
                    if (u.isAppUpdateBlocked() || dlGen != u.appInstallGen || !dlFlavor.equals(u.wantFlavor())) {
                        if (dlFile != null) dlFile.delete();
                        u.prefs().edit().remove("appStaged").apply();
                        if (dlFile != null && dlFile.equals(u.app.file)) { u.app.file = null; u.app.url = null; }
                        u.app.set("unknown", "");
                        needRecheck = u.appRecheckAfterInFlight;
                        u.appRecheckAfterInFlight = false;
                    } else {
                        // 待装记录：进程被杀 / 冷启动后，点之前那条「已下载」通知还能接着装（#123-2）
                        u.prefs().edit().putString("appStaged", new JSONObject().put("file", dlFile.getPath())
                            .put("size", dlFile.length()).put("sha256", dlSha == null ? "" : dlSha).put("url", dlUrl)
                            .put("latest", dlLatest).put("flavor", dlFlavor).toString()).apply();
                        it.set("ready", via != null ? Tr.f("从 {0} 下载", via) : "");
                        if (user) {
                            AppInstallTask.ClaimResult cr = claimAppInstallLocked(u, true);
                            if (cr.status == AppInstallTask.ClaimStatus.CLAIMED) claimed = cr.task;
                        }
                    }
                }
                if (needRecheck) { u.checkAsync(true); return; }
                if (claimed != null) executeAppInstallTask(u, claimed, AppInstallTask.DEFAULT_EXECUTOR);
                else if (!user) maybeSilentInstallApp(u);
                return;
            }
            if (it == u.devkit) {
                JSONObject st = DevkitPlan.toStagedJson(
                    it.file, it.base, it.sha, it.tarSha, it.modules != null ? it.modSha : null, it.moduleIds);
                u.prefs().edit().putString("devkitStaged", st.toString()).apply();
            }
            synchronized (u) {
                it.set("ready", via != null ? Tr.f("从 {0} 下载", via) : "");
            }
            if (user) UpdaterDevkitOps.startDevkitApply(u);
            else { notifyReady(u, it); releaseApp(u); }
        } catch (Exception e) {
            boolean needRecheck = false;
            if (it == u.app) {
                if (dlFile != null) dlFile.delete();
                synchronized (u) {
                    u.prefs().edit().remove("appStaged").apply();
                    if (dlGen == u.appInstallGen && dlFlavor.equals(u.wantFlavor())) {
                        it.set("error", e.getMessage());
                    } else {
                        if (dlFile != null && dlFile.equals(u.app.file)) { u.app.file = null; u.app.url = null; }
                        it.set("unknown", "");
                    }
                    needRecheck = u.appRecheckAfterInFlight;
                    u.appRecheckAfterInFlight = false;
                }
                if (needRecheck) u.checkAsync(true);
                return;
            }
            synchronized (u) {
                it.set("error", e.getMessage());
                if (it == u.devkit) u.repairing = false;
            }
            if (it == u.devkit) releaseApp(u);
        }
    }

    /** 模块化：按依赖顺序逐块下到 files/（断点续传、两个来源互为备用、按 modules.json 的 sha256 核），全部下完才落 modules.json */
    private static void downloadModules(Updater u, Updater.Item it) throws Exception {
        JSONObject mj = new JSONObject(new String(it.modules, StandardCharsets.UTF_8));
        long[] before = {0};
        Installer ins = new Installer(u.env, new Installer.Progress() {
            public void step(String m) { Log.i(Updater.TAG, "devkit: " + m); if (m.startsWith("  ")) it.message = m.trim(); }
            public void bytes(long d, long t) { it.done = before[0] + d; it.total = it.size; }
        });
        for (JSONObject m : Installer.moduleOrder(mj, it.moduleIds)) {
            JSONObject gz = m.getJSONObject("gz");
            String file = gz.getString("file");
            ins.download(it.base + file, Updater.devkitMirror(it.base, file), new File(u.env.files, file), gz.optLong("bytes"), gz.getString("sha256"));
            before[0] += gz.optLong("bytes");
        }
        Installer.write(it.file, new String(it.modules, StandardCharsets.UTF_8));
    }

    /** 下载来的 APK 必须是本应用、同一把签名钥匙。签名不同系统本来也拒装，这里先挡住，免得弹一个必失败的确认框 */
    static void checkApkSigner(Updater u, File apk) throws Exception { checkApkSigner(u, apk, u.wantFlavor()); }

    static void checkApkSigner(Updater u, File apk, String expectedFlavor) throws Exception {
        PackageManager pm = u.ctx.getPackageManager();
        PackageInfo a = Apk.archiveInfo(u.ctx, apk);
        if (a == null || !u.ctx.getPackageName().equals(a.packageName)) throw new IOException(UpdaterCodexHelper.wrongPkgError());
        String sa = Apk.signer(a);
        if (!sa.equals(Apk.signer(pm.getPackageInfo(u.ctx.getPackageName(), Apk.SIG_FLAGS)))) {
            throw new IOException(Tr.t("安装包签名与本应用不一致，拒绝安装"));
        }
        // 只比「已装的那张」不够：已装的被换过（root、别的安装途径），比较基准就跟着换了。另外钉死发布证书（更新链复盘 U-03）
        if (!UpdaterCodexHelper.isAllowedSigner(AppConfig.APP_ENGINE, sa)) throw new IOException(UpdaterCodexHelper.wrongSignerError());
        String got = a.applicationInfo != null && a.applicationInfo.targetSdkVersion >= 29 ? "36" : "28";
        if (!got.equals(expectedFlavor)) throw new IOException(Tr.f("下载的是 targetSdk {0} 的安装包，要的是 {1}", got, expectedFlavor));
        // 比真实版本号，别只信更新源声称的 tag（审查 10-29 第六份 低1）：同版本只在换 28/36 时才装，不然中间人能让它反复重装
        PackageInfo me = pm.getPackageInfo(u.ctx.getPackageName(), 0);
        String mine = u.ctx.getApplicationInfo().targetSdkVersion >= 29 ? "36" : "28";
        long va = versionCode(a), vm = versionCode(me);
        if (va < vm || (va == vm && got.equals(mine))) {
            throw new IOException(Tr.f("下载的安装包版本（{0}）不比已装的新，不装", a.versionName));
        }
    }

    /** 版本号：PackageInfo.getLongVersionCode 是 API 28 才有的，Android 8.0/8.1（minSdk 26）上直接调会 NoSuchMethodError（#123-1） */
    private static long versionCode(PackageInfo pi) {
        return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
    }

    /** 推迟 APK，等工具包这一步走完（synchronized 防与 releaseApp 丢唤醒） */
    static boolean deferApp(Updater u, boolean user) {
        synchronized (u) {
            if (!u.devkitMoving()) return false;
            u.appWaiting = true;
            u.appWaitingUser |= user;
            u.app.set("ready", AppInstallTask.devkitBusyMessage(u));
            return true;
        }
    }

    /** 工具包这一步走完（下完 / 装完 / 出错）：放行等着的 APK */
    static void releaseApp(Updater u) { releaseApp(u, AppInstallTask.DEFAULT_EXECUTOR); }

    static void releaseApp(Updater u, AppInstallTask.Executor exec) {
        boolean user;
        AppInstallTask claimed = null;
        synchronized (u) {
            if (!u.appWaiting || u.devkitMoving()) return;
            user = u.appWaitingUser;
            u.appWaiting = false;
            u.appWaitingUser = false;
            if (!"ready".equals(u.app.state) || !u.appInstallTaskId.isEmpty()) return;
            if (user) {
                AppInstallTask.ClaimResult cr = claimAppInstallLocked(u, true);
                if (cr.status == AppInstallTask.ClaimStatus.CLAIMED) claimed = cr.task;
            }
        }
        if (claimed != null) executeAppInstallTask(u, claimed, exec);
        else if (!user) maybeSilentInstallApp(u, exec);
    }

    /** 已在 Updater.installApp 完成 appUpdateBlocked 守卫后的安装主体（短锁认领 -> 锁外校验 -> 提交前核代次与身份） */
    static void installAppBody(Updater u) { installAppBody(u, AppInstallTask.DEFAULT_EXECUTOR); }

    static void installAppBody(Updater u, AppInstallTask.Executor exec) {
        AppInstallTask.ClaimResult cr;
        synchronized (u) { cr = claimAppInstallLocked(u, true); }
        if (cr.status == AppInstallTask.ClaimStatus.CLAIMED) executeAppInstallTask(u, cr.task, exec);
    }

    private static void failAppInstall(Updater u, AppInstallTask task, String errMsg, boolean deleteBadFile, AppInstallTask.Executor exec) {
        boolean needRecheck;
        synchronized (u) {
            if (isCurrentAppInstallLocked(u, task)) {
                if (deleteBadFile) {
                    if (task.file != null) task.file.delete();
                    u.prefs().edit().remove("appStaged").apply();
                }
                u.appInstallTaskId = "";
                u.app.set("error", errMsg);
            } else {
                AppInstallTask.releaseStaleClaimLocked(u, task);
            }
            needRecheck = u.appRecheckAfterInFlight;
            u.appRecheckAfterInFlight = false;
        }
        if (needRecheck) exec.triggerCheckAsync(u, true);
    }

    private static String runDefaultSilentPipeInstall(AppInstallTask task) {
        boolean fg = MainActivity.appForeground();
        if (!fg) GatewayService.pause(true);
        try { return Priv.pipeInstall(task.file, fg, task.latest); }
        finally { if (!fg) GatewayService.pause(false); }
    }

    /** 锁外校验不可变快照，提交前在短锁内复核代次、任务身份与工具包占用，杜绝自动/手动竞态与跨方案误装。 */
    static void executeAppInstallTask(Updater u, AppInstallTask task, AppInstallTask.Executor exec) {
        if (task.file == null || !task.file.isFile()) {
            failAppInstall(u, task, Tr.t("安装包不见了，重新检查更新"), false, exec);
            return;
        }
        try { exec.verifySigner(u, task); }
        catch (Exception e) { failAppInstall(u, task, e.getMessage(), true, exec); return; }
        try {
            if (!UpdaterVersionHelper.isSha(task.sha) || !task.sha.equals(exec.computeSha256(task.file))) {
                throw new IOException(Tr.t("安装包和下载时校验的不是同一份，已删掉，重新检查更新"));
            }
        } catch (Exception e) { failAppInstall(u, task, e.getMessage(), true, exec); return; }

        boolean aborted = false, needRecheck = false;
        synchronized (u) {
            if (!isCurrentAppInstallLocked(u, task)) {
                AppInstallTask.releaseStaleClaimLocked(u, task);
                needRecheck = u.appRecheckAfterInFlight;
                u.appRecheckAfterInFlight = false;
                aborted = true;
            } else if (u.devkitMoving()) {
                u.appInstallTaskId = "";
                u.appWaiting = true;
                u.appWaitingUser |= task.user;
                u.app.set("ready", AppInstallTask.devkitBusyMessage(u));
                return;
            }
        }
        if (aborted) { if (needRecheck) exec.triggerCheckAsync(u, true); return; }

        if (!task.user && (task.forceSystem || !exec.canSilentInstall(u) || exec.isAppForeground())) {
            boolean shouldNotify = false, recheckAfter = false;
            synchronized (u) {
                if (isCurrentAppInstallLocked(u, task)) {
                    u.appInstallTaskId = "";
                    u.app.set("ready", "");
                    shouldNotify = true;
                } else {
                    AppInstallTask.releaseStaleClaimLocked(u, task);
                    recheckAfter = u.appRecheckAfterInFlight;
                    u.appRecheckAfterInFlight = false;
                }
            }
            if (recheckAfter) exec.triggerCheckAsync(u, true);
            else if (shouldNotify) exec.notifyReady(u);
            return;
        }
        if (!task.forceSystem && exec.canSilentInstall(u)) {
            String out;
            if (exec == AppInstallTask.DEFAULT_EXECUTOR) {
                out = runDefaultSilentPipeInstall(task);
            } else {
                boolean fg = exec.isAppForeground();
                if (!fg) exec.pauseGateway(true);
                try { out = exec.pipeInstall(task.file, fg, task.latest); }
                finally { if (!fg) exec.pauseGateway(false); }
            }
            Log.i(Updater.TAG, "pm install → " + out);
            if (Updater.sdkTooOld(out) && "28".equals(task.flavor)) { markOnly36(u, out.trim(), task, exec); return; }
            boolean recheckAfter = false;
            synchronized (u) {
                if (isCurrentAppInstallLocked(u, task)) {
                    u.appInstallTaskId = "";
                    if (out != null && out.contains("Success")) {
                        u.prefs().edit().remove("appStaged").apply();
                        u.app.set("uptodate", "");
                    } else {
                        u.app.silentFail = true;
                        u.prefs().edit().putBoolean("appSilentFail", true).apply();
                        u.app.set("ready", Tr.f("静默安装失败（{0}），点安装走系统确认", out == null ? "" : out));
                    }
                } else {
                    AppInstallTask.releaseStaleClaimLocked(u, task);
                }
                recheckAfter = u.appRecheckAfterInFlight;
                u.appRecheckAfterInFlight = false;
            }
            if (recheckAfter) exec.triggerCheckAsync(u, true);
            return;
        }
        if (exec.isAppForeground()) {
            u.prefs().edit().putLong("reopenAt", System.currentTimeMillis()).apply();
        }
        try { exec.systemInstall(u, task); }
        catch (Exception e) { failAppInstall(u, task, Tr.t("安装失败：") + e.getMessage(), false, exec); }
    }

    /** 自动模式：Shizuku 可用、没有任务在跑、界面不在前台 —— 统一短锁认领后静默装；否则通知用户 */
    static void maybeSilentInstallApp(Updater u) { maybeSilentInstallApp(u, AppInstallTask.DEFAULT_EXECUTOR); }

    static void maybeSilentInstallApp(Updater u, AppInstallTask.Executor exec) {
        if (!u.loopOn || u.isAppUpdateBlocked()) return;
        boolean silentFail;
        synchronized (u) {
            if (!"ready".equals(u.app.state) || !u.appInstallTaskId.isEmpty()) return;
            if (u.devkitMoving()) {
                u.appWaiting = true;
                u.app.set("ready", AppInstallTask.devkitBusyMessage(u));
                return;
            }
            silentFail = u.app.silentFail;
        }
        if (!silentFail && exec.canSilentInstall(u) && !exec.isAppForeground()) {
            AppInstallTask.ClaimResult cr;
            synchronized (u) { cr = claimAppInstallLocked(u, false); }
            if (cr.status == AppInstallTask.ClaimStatus.CLAIMED) executeAppInstallTask(u, cr.task, exec);
        } else {
            boolean shouldNotify;
            synchronized (u) { shouldNotify = "ready".equals(u.app.state) && u.appInstallTaskId.isEmpty(); }
            if (shouldNotify) exec.notifyReady(u);
        }
    }

    static void onInstallResult(Updater u, String what, boolean ok, String msg) {
        onInstallResult(u, what, ok, msg, AppInstallTask.DEFAULT_EXECUTOR);
    }

    static void onInstallResult(Updater u, String what, boolean ok, String msg, AppInstallTask.Executor exec) {
        Updater.Item it = "app".equals(what) ? u.app : null;
        if (it == null) return;
        boolean mark36 = false;
        boolean needRecheck = false;
        synchronized (u) {
            u.appInstallTaskId = "";
            if (!ok && Updater.sdkTooOld(msg) && "28".equals(u.wantFlavor())) {
                mark36 = true;
            } else if (ok) {
                u.appInstallGen++;
                u.prefs().edit().remove("appStaged").apply();
                u.appRecheckAfterInFlight = false;
                it.set("uptodate", "");
            } else if (u.appRecheckAfterInFlight) {
                u.appRecheckAfterInFlight = false;
                if (u.app.file != null && !u.app.file.getName().endsWith("-" + u.wantFlavor() + ".apk")) {
                    u.app.file.delete();
                    u.app.file = null;
                    u.app.url = null;
                    u.prefs().edit().remove("appStaged").apply();
                }
                it.set("unknown", "");
                needRecheck = true;
            } else {
                it.set("ready", msg);
            }
        }
        if (mark36) markOnly36(u, msg, null, exec);
        else if (needRecheck) exec.triggerCheckAsync(u, true);
    }

    static void notifyReady(Updater u, Updater.Item it) {
        String text = it == u.app ? Tr.f("新版本 v{0} 已下载，点此安装", u.app.latest)
            : Tr.f("开发工具包 {0} 已下载。点此安装（约 1–2 分钟，期间暂停服务）；不点的话下次打开应用且空闲时自动装", u.devkit.latest);
        PendingIntent pi = PendingIntent.getActivity(u.ctx, it == u.app ? 21 : 22,
            MainActivity.internal(u.ctx, MainActivity.ACTION_UPDATE).putExtra("item", it.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(u.ctx, Updater.CH)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(Tr.f("{0} 有更新", Tr.t(it.name)))
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build();
        u.ctx.getSystemService(NotificationManager.class).notify(it == u.app ? 21 : 20, n);
    }
}
