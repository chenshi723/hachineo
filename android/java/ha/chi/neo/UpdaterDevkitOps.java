package ha.chi.neo;

import android.app.NotificationManager;
import android.content.Intent;
import android.util.Log;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/**
 * Updater 的开发工具包（devkit）本地导入、暂存替换、后台完整性校验与自修复协作者。
 * 并发状态与代次围栏全部以 Updater 实例为锁（synchronized (u)），保持线程名与状态机语义完全一致。
 */
final class UpdaterDevkitOps {
    private UpdaterDevkitOps() {}

    private static final class Unverified extends IOException {
        Unverified() { super(Tr.t("已下载的工具包核实不了来源，已删除；重新检查更新会再下一次")); }
    }

    /** 更新卡片的「从本地文件安装」：在 MainActivity 的线程里调，进度打到安装界面。id 为 null = 用户确认过硬装 */
    static void applyLocalDevkit(Updater u, Installer ins, Installer.Source src, long total, boolean gzip,
                                 String sha, JSONObject id) throws Exception {
        if (u.devkitMoving()) throw new IOException(Tr.t("工具包正在下载或安装，等它结束再试"));
        // 本地文件也能装旧版（0.6.9 审计 14-03）：认得出是哪一版、又比当前已装（未知时按 APK 钉子）旧，就要用户点头
        String tag = id != null ? id.optString("tag") : "";
        JSONObject pin = Updater.devkitPin(u.ctx);
        String floor = Updater.downgradeFloorForInstall(tag, Updater.tagOf(u.installedDevkitBase()), pin != null ? pin.optString("tag", "") : "", false);
        if (floor != null && !UpdaterDevkitStaging.allowDevkitDowngrade(tag, floor, Tr.t("从本地文件安装开发工具包"))) {
            throw new IOException(Tr.f("{0} 比现在装着的开发工具包旧，没有安装", tag));
        }
        synchronized (u) {
            if (u.devkitMoving()) throw new IOException(Tr.t("工具包正在下载或安装，等它结束再试"));
            u.devkitVerifyGen++;
            u.devkitVerifyTaskId = "";
            u.devkit.set("installing", "");
        }
        GatewayService.pause(true);
        try {
            for (int i = 0; i < 40 && Updater.pingGateway(); i++) Thread.sleep(250);
            String base = id != null ? id.optString("base") : "";
            String gzSha = id != null && !id.optString("sha256").isEmpty() ? id.optString("sha256") : sha;
            String tarSha = id != null ? id.optString("tarSha256", null) : null;
            ins.installDevkit(src.open(), total, gzip, base, gzSha, tarSha);
            u.clearDevkitRepairGuard();
            u.refreshCurrent();
            u.devkit.set("uptodate", id != null ? "" : Tr.t("本地文件（未核对来源）"));
            Ledger.add(u.env, "install", true, Tr.t("从本地文件装上 ") + (id != null ? id.optString("tag") : sha.substring(0, 12)),
                new JSONObject().put("sha256", gzSha).put("verified", id != null));
        } catch (Exception e) {
            u.devkit.set("error", e.getMessage());
            Ledger.add(u.env, "install", false, Tr.t("本地安装失败：") + e.getMessage(), null);
            throw e;
        } finally {
            GatewayService.pause(false);
            UpdaterAppFlow.releaseApp(u);
        }
    }

    /** 交给界面做：替换期间网关要停，界面切回安装进度页 */
    static void startDevkitApply(Updater u) {
        try {
            if (Updater.gatewayBusy()) {
                synchronized (u) { u.devkitLaunching = false; u.devkit.set("ready", Tr.t("有任务正在跑，等它结束再装")); }
                UpdaterAppFlow.releaseApp(u);
                return;
            }
            u.ctx.startActivity(MainActivity.internal(u.ctx, MainActivity.ACTION_APPLY_DEVKIT).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            synchronized (u) { u.devkitLaunching = false; }
            UpdaterAppFlow.releaseApp(u);
            Log.w(Updater.TAG, "startDevkitApply failed", e);
        }
    }

    /** 从 prefs 接上的待装工具包：按下载时同样的规矩再核一遍来源（11-03 审查 L-15） */
    private static void verifyStaged(Updater u) throws Exception {
        String base = u.devkit.base, tag = Updater.tagOf(base);
        JSONObject pin = Updater.devkitPin(u.ctx);
        if (u.devkit.modules != null) {
            JSONObject pm = pin == null ? null : pin.optJSONObject("modules");
            boolean ok = pm != null && u.devkit.modSha.equals(pm.optString("sha256"));
            if (!ok) {
                byte[][] got = new byte[1][];
                UpdaterDevkitStaging.fetchDevkitFile(base, "modules.json.sig", got, 0);
                JSONObject mj = new JSONObject(new String(u.devkit.modules, StandardCharsets.UTF_8));
                ok = Ed25519.verifyIndex(u.devkit.modules, new String(got[0], StandardCharsets.UTF_8)) && tag.equals(mj.optString("release"));
            }
            if (!ok) throw new Unverified();
            return;
        }
        JSONObject pgz = pin == null ? null : pin.optJSONObject("gz");
        if (pgz != null && u.devkit.sha != null && u.devkit.sha.equals(pgz.optString("sha256"))) return;
        byte[][] got = new byte[1][];
        UpdaterDevkitStaging.fetchDevkitFile(base, "devkit.lock.json", got, 0);
        JSONObject lock = new JSONObject(new String(got[0], StandardCharsets.UTF_8));
        JSONObject lgz = lock.optJSONObject("gz");
        if (!Updater.lockSigned(base, got[0]) || lgz == null || u.devkit.sha == null || !u.devkit.sha.equals(lgz.optString("sha256"))) {
            throw new Unverified();
        }
    }

    /** interactive=false 用于冷启动 boot()：过期或降级的暂存包直接丢弃清理并返回 false，绝不在启动阶段弹确认框阻塞 */
    static boolean applyDevkit(Updater u, Installer ins, boolean interactive) throws Exception {
        try {
            String tag = Updater.tagOf(u.devkit.base);
            if (!interactive && Updater.stagedDevkitOutdated(tag, UpdaterDevkitStaging.devkitFloor(u))) {
                Log.i(Updater.TAG, "启动时跳过并清理过期的待装工具包 " + tag);
                synchronized (u) {
                    u.repairing = false;
                    u.devkitLaunching = false;
                    UpdaterDevkitStaging.clearStagedDevkitLocked(u, null, UpdaterDevkitStaging.pinnedInstalled(u) ? "uptodate" : "unknown");
                }
                UpdaterAppFlow.releaseApp(u);
                return false;
            }
            JSONObject pin = Updater.devkitPin(u.ctx);
            String floor = Updater.downgradeFloorForInstall(tag, Updater.tagOf(u.installedDevkitBase()), pin != null ? pin.optString("tag", "") : "", u.repairing);
            if (floor != null) {
                if (!interactive) {
                    Log.i(Updater.TAG, "启动时跳过降级工具包 " + tag + "（当前 " + floor + "）");
                    synchronized (u) {
                        u.repairing = false;
                        u.devkitLaunching = false;
                        UpdaterDevkitStaging.clearStagedDevkitLocked(u, null, UpdaterDevkitStaging.pinnedInstalled(u) ? "uptodate" : "unknown");
                    }
                    UpdaterAppFlow.releaseApp(u);
                    return false;
                }
                if (!UpdaterDevkitStaging.allowDevkitDowngrade(tag, floor, u.repairing ? Tr.t("修复开发工具包") : Tr.t("安装开发工具包"))) {
                    synchronized (u) {
                        u.repairing = false;
                        u.devkitLaunching = false;
                        UpdaterDevkitStaging.clearStagedDevkitLocked(u, null, UpdaterDevkitStaging.pinnedInstalled(u) ? "uptodate" : "unknown");
                    }
                    UpdaterAppFlow.releaseApp(u);
                    throw new IOException(Tr.f("{0} 比现在装着的开发工具包旧，没有安装", tag));
                }
            }
            final long applyGen;
            final boolean needVerifyStaged;
            synchronized (u) {
                applyGen = ++u.devkitVerifyGen;
                u.devkitVerifyTaskId = "";
                u.devkitLaunching = false;
                needVerifyStaged = u.isStagedFromPrefsLocked();
                u.devkit.set("installing", "");
            }
            try {
                // 落盘以后可能过了好几天、经历过 APK 升级：装之前再核一遍，坏了就删掉重下，不拿它去换掉能用的旧版
                ins.step(Tr.t("核对已下载的工具包…"));
                if (u.devkit.modSha != null
                    ? !u.devkit.modSha.equals(Installer.sha256(u.devkit.file))
                    : u.devkit.sha != null && !u.devkit.sha.equals(Installer.sha256(u.devkit.file))) {
                    u.devkit.file.delete();
                    u.prefs().edit().remove("devkitStaged").apply();
                    throw new IOException(Tr.t("已下载的工具包校验不通过，已删除；重新检查更新会再下一次"));
                }
                if (needVerifyStaged) {
                    try { verifyStaged(u); }
                    catch (Exception e) {
                        // 连不上网核不了：留着下次再核；核出来不对：删掉
                        if (e instanceof Unverified) { u.devkit.file.delete(); u.prefs().edit().remove("devkitStaged").apply(); }
                        throw e;
                    }
                    synchronized (u) {
                        if (applyGen == u.devkitVerifyGen) u.setStagedFromPrefsLocked(false);
                    }
                }
            } catch (Exception e) {
                u.devkit.set("error", e.getMessage());
                UpdaterAppFlow.releaseApp(u);
                throw e;
            }
            GatewayService.pause(true);
            try {
                for (int i = 0; i < 40 && Updater.pingGateway(); i++) Thread.sleep(250);
                if (u.devkit.modules != null) ins.installModules(u.devkit.modules, u.devkit.moduleIds, u.devkit.base, u.devkit.sha, false);
                else ins.installDevkit(u.devkit.file.getPath(), u.devkit.base, u.devkit.sha, u.devkit.tarSha);
                u.devkit.file.delete();
                u.prefs().edit().remove("devkitStaged").apply();
                u.devkitRepairLoopBlocked = false;
                UpdaterRepairGuard.onApplyDone(u.ctx, u.ctx != null ? u.prefs() : null, u.repairing, u.devkit.sha, Updater.tagOf(u.devkit.base), System.currentTimeMillis());
                u.refreshCurrent();
                u.devkit.set("uptodate", "");
                u.ctx.getSystemService(NotificationManager.class).cancel(20);
                Ledger.add(u.env, u.repairing ? "repair" : "install", true,
                    (u.repairing ? Tr.t("修复完成：重装 ") : Tr.t("已装上 ")) + Updater.tagOf(u.devkit.base),
                    new JSONObject().put("sha256", u.devkit.sha));
                return true;
            } catch (Exception e) {
                u.devkit.set("error", e.getMessage());
                Ledger.add(u.env, u.repairing ? "repair" : "install", false,
                    (u.repairing ? Tr.t("修复失败：") : Tr.t("安装失败：")) + e.getMessage(), null);
                throw e;
            } finally {
                GatewayService.pause(false);
            }
        } finally {
            synchronized (u) {
                u.repairing = false;
                u.devkitLaunching = false;
            }
            UpdaterAppFlow.releaseApp(u);
        }
    }

    private static void recheckAfterVerify(Updater u) {
        if (!u.recheckDevkit) return;
        u.recheckDevkit = false;
        new Thread(() -> {
            try { for (int i = 0; i < 120 && u.checking; i++) Thread.sleep(250); }
            catch (InterruptedException ignored) { /* 线程中断后直接补查 */ }
            u.checkAsync(true);
        }, "upd-recheck").start();
    }

    static JSONObject verifyAsync(Updater u, boolean full) {
        JSONObject r = new JSONObject();
        try {
            if (!u.env.devkitReady()) return r.put("ok", false).put("message", Tr.t("开发工具包还没装好"));
            final String prev, prevMsg, taskId;
            final long vGen;
            synchronized (u) {
                if (u.devkitMoving()) return r.put("ok", true).put("message", Tr.t("进行中"));
                prev = u.devkit.state;
                prevMsg = u.devkit.message;
                vGen = ++u.devkitVerifyGen;
                taskId = UpdaterRepairGuard.nextTaskId(vGen);
                u.devkitVerifyTaskId = taskId;
                u.devkit.set("verifying", full ? Tr.t("逐个文件核对哈希") : "");
                u.devkit.done = 0;
                u.devkit.total = 0;
            }
            new Thread(() -> {
                try {
                    JSONObject v = u.installer(u.devkit).verifyDevkit(full);
                    int nBad = v.optInt("missing") + v.optInt("changed");
                    boolean manifest = v.optBoolean("manifest"), repairLoop, shouldRecheck = false;
                    synchronized (u) {
                        if (!UpdaterRepairGuard.canCommitVerify(vGen, u.devkitVerifyGen, u.devkit.state, taskId, u.devkitVerifyTaskId)) {
                            Log.i(Updater.TAG, "工具包校验结果已过时，忽略写回");
                            return;
                        }
                        repairLoop = UpdaterRepairGuard.onVerifyResult(
                            u.ctx != null ? u.prefs() : null, full, u.installedDevkitSha(), Updater.tagOf(u.installedDevkitBase()),
                            v, vGen, u.devkitVerifyGen, taskId, u.devkitVerifyTaskId);
                        u.lastVerify = v;
                        u.devkitRepairLoopBlocked = manifest && nBad > 0 && repairLoop;
                        if (!manifest) {
                            u.devkit.set(full ? "damaged" : prev, full ? Tr.t("这一版工具包没带文件清单，没法逐个核对；可以修复（重装同一版本）") : prevMsg);
                            shouldRecheck = !full;
                        } else if (nBad == 0) {
                            u.devkit.set(UpdaterRepairGuard.nextStateAfterVerify(prev, full, true, true, false),
                                full ? Tr.f("已核对 {0} 个文件，全部完好", v.optInt("total")) : prevMsg);
                            shouldRecheck = true;
                        } else {
                            u.devkit.set(repairLoop ? "error" : "damaged", UpdaterRepairGuard.formatVerifyBadMsg(v, repairLoop));
                        }
                    }
                    if (full || nBad > 0 || !manifest) {
                        UpdaterRepairGuard.logVerifyLedger(u.env, full, manifest, nBad, Updater.tagOf(u.installedDevkitBase()), repairLoop, v);
                    }
                    if (shouldRecheck) recheckAfterVerify(u);
                    UpdaterRepairGuard.notifyOrCancelDamaged(u.ctx, Updater.CH, full, manifest, nBad, repairLoop, v);
                } catch (Exception e) {
                    boolean committed = false;
                    synchronized (u) {
                        if (UpdaterRepairGuard.canCommitVerify(vGen, u.devkitVerifyGen, u.devkit.state, taskId, u.devkitVerifyTaskId)) {
                            u.recheckDevkit = false;
                            u.devkit.set("error", Tr.t("校验失败：") + e.getMessage());
                            committed = true;
                        }
                    }
                    if (committed) Ledger.add(u.env, "verify", false, Tr.t("校验失败：") + e.getMessage(), null);
                } finally {
                    UpdaterAppFlow.releaseApp(u);
                }
            }, "upd-verify").start();
            return r.put("ok", true).put("message", full ? Tr.t("开始逐个核对（一两分钟）") : Tr.t("开始核对"));
        } catch (Exception e) {
            try { r.put("ok", false).put("message", e.getMessage()); } catch (Exception ignored) { /* 写回错误 JSON 失败忽略 */ }
            return r;
        }
    }

    /** 修复：把已装的那一版（不知道是哪版就用本 APK 内置的那版）重新下载、重装。用户自装的 pip / npm 包照常保留 */
    static JSONObject repair(Updater u) {
        JSONObject r = new JSONObject();
        final long gen;
        synchronized (u) {
            if (u.devkitMoving()) {
                try { return r.put("ok", true).put("message", Tr.t("进行中")); } catch (Exception ignored) { return r; }
            }
            gen = ++u.devkitVerifyGen;
            u.devkitVerifyTaskId = "";
            u.devkit.set("downloading", "");
            u.repairing = true;
        }
        boolean started = false;
        boolean committedPlan = false;
        try {
            String base = u.installedDevkitBase();
            if (base.isEmpty()) base = UpdaterDevkitStaging.pinnedDevkitBase(u);
            boolean modular = new Installer(u.env, null).readModules() != null;
            JSONObject pin = Updater.devkitPin(u.ctx), lock;
            if ((pin == null || base.equals(pin.optString("base")))
                && UpdaterRepairGuard.blockIfRepeatRepair(u.ctx != null ? u.prefs() : null, u.env, u.installedDevkitSha(), Updater.tagOf(base), r)) {
                return r;
            }
            byte[] lockBytes = null;
            boolean verifiedLock = false;
            if (pin != null && base.equals(pin.optString("base")) && pin.optJSONObject("gz") != null) {
                lock = pin;
            } else {
                byte[][] got = new byte[1][];
                UpdaterDevkitStaging.fetchDevkitFile(base, "devkit.lock.json", got, 0);
                lockBytes = got[0];
                lock = new JSONObject(new String(lockBytes, StandardCharsets.UTF_8));
                // 整包重装同样要清单可信（审查 H3）：没签名的整包旧版，改装本 APK 钉的那版
                if (!modular) {
                    verifiedLock = Updater.lockSigned(base, lockBytes);
                    if (!verifiedLock && pin != null && pin.optJSONObject("gz") != null) {
                        base = pin.optString("base");
                        lock = pin;
                        lockBytes = null;
                    }
                }
            }
            String tag = Updater.tagOf(base);
            if (!DevkitPlan.isCompatible(u.ctx.getPackageName(), Updater.DEVKIT_COMPAT, lock.optString("target"), lock.optInt("compat", 1))) {
                return r.put("ok", false).put("message", UpdaterCodexHelper.devkitIncompatibleError(tag));
            }
            // 锁外通过同一 DevkitPlan 投影并完成验签，核验通过才一次性提交并起下载线程
            DevkitPlan plan = UpdaterDevkitStaging.buildDevkitPlan(u, base, tag, lock, modular);
            if (!plan.isModular() && lock != pin && !verifiedLock && !Updater.lockSigned(base, lockBytes)) {
                synchronized (u) { UpdaterDevkitStaging.dropDevkitPlan(u); } // 同 checkDevkit：没核实的地址别留着给后面的「更新」「重试」用（审查 A5）
                return r.put("ok", false).put("message", Tr.f("{0} 的工具包清单没核实成（签名对不上或没取到）；过会儿再试", plan.tag));
            }
            if (UpdaterRepairGuard.blockIfRepeatRepair(u.ctx != null ? u.prefs() : null, u.env, plan.sha, plan.tag, r)) return r;
            if (!u.commitRepairPlanLocked(gen, plan)) {
                return r.put("ok", true).put("message", Tr.t("进行中"));
            }
            committedPlan = true;
            Ledger.add(u.env, "repair", true, Tr.t("开始修复：重新下载 ") + plan.tag, null);
            new Thread(() -> UpdaterAppFlow.download(u, u.devkit, true), "upd-dl-devkit").start();
            started = true;
            return r.put("ok", true).put("message", Tr.f("开始下载 {0} 用于修复", plan.tag));
        } catch (Exception e) {
            Ledger.add(u.env, "repair", false, Tr.t("修复没开始：") + e.getMessage(), null);
            try { r.put("ok", false).put("message", Tr.t("修复没开始：") + e.getMessage()); } catch (Exception ignored) { /* 写回错误 JSON 失败忽略 */ }
            return r;
        } finally {
            if (!started) {
                synchronized (u) {
                    if (gen == u.devkitVerifyGen) {
                        u.repairing = false;
                        if (committedPlan) UpdaterDevkitStaging.dropDevkitPlan(u);
                        if ("downloading".equals(u.devkit.state)) u.devkit.set("error", r.optString("message", ""));
                        if (r.optBoolean("repairLoopBlocked")) u.devkitRepairLoopBlocked = true;
                    }
                }
                UpdaterAppFlow.releaseApp(u);
            }
        }
    }
}
