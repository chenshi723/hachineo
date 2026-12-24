package ha.chi.neo;

import android.app.NotificationManager;
import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Updater 的开发工具包（devkit）清单拉取、签名校验、身份识别、暂存恢复与原子计划提交协作者。
 * 所有涉及 devkit 内存字段与暂存记录的状态修改均以 Updater 实例作为锁（synchronized (u)）。
 */
final class UpdaterDevkitStaging {
    private UpdaterDevkitStaging() {}

    /** 上次下好、还没装的工具包（进程重启后状态在内存里没了，靠这条记录接上） */
    static void restoreStagedDevkit(Updater u) {
        try {
            JSONObject st = new JSONObject(u.prefs().getString("devkitStaged", "{}"));
            DevkitPlan staged = DevkitPlan.fromStagedJson(st, Installer.DEVKIT_MIRROR);
            if (staged != null) {
                synchronized (u) {
                    u.commitPlanLocked(staged, "ready", "");
                    u.setStagedFromPrefsLocked(true);
                }
                u.dropStagedIfInstalled();
                u.dropStagedIfOutdated();
            } else if (u.prefs().contains("devkitStaged")) {
                new File(st.optString("file", "/nonexistent")).delete();
                u.prefs().edit().remove("devkitStaged").apply();
            }
        } catch (Exception ignored) {
            u.prefs().edit().remove("devkitStaged").apply();
        }
    }

    /** 清掉暂存工具包的落盘文件、待装记录、通知与内存计划（keepModules 非空时保留新清单里同文件名且同 sha256 的模块分块包供续用） */
    static void clearStagedDevkitLocked(Updater u, JSONObject keepModules, String nextState) {
        Updater.requireLock(u);
        u.devkitVerifyGen++;
        u.devkitVerifyTaskId = "";
        if (u.devkit.file != null) deleteDownloadArtifacts(u.devkit.file);
        JSONObject oldMj = DevkitPlan.parseJsonBytesOrNull(u.devkit.modules);
        for (String fn : DevkitPlan.obsoleteModuleFileNames(oldMj, keepModules)) {
            deleteDownloadArtifacts(new File(u.env.files, fn));
        }
        u.prefs().edit().remove("devkitStaged").apply();
        try { u.ctx.getSystemService(NotificationManager.class).cancel(20); }
        catch (Exception ignored) { /* 取消通知失败不影响清理 */ }
        dropDevkitPlan(u);
        u.setStagedFromPrefsLocked(false);
        u.refreshCurrent();
        if (nextState != null) u.devkit.set(nextState, "");
    }

    private static void deleteDownloadArtifacts(File f) {
        f.delete();
        new File(f.getPath() + ".part").delete();
        new File(f.getPath() + ".part.seg").delete();
        new File(f.getPath() + ".sha256").delete();
    }

    /** 已下载待装的那份其实已经装上了（上次被打断、recover() 接着装完的）：删掉，别再装一遍 */
    static void dropStagedIfInstalledLocked(Updater u) {
        Updater.requireLock(u);
        if (u.devkitLaunching || !"ready".equals(u.devkit.state) || u.devkit.sha == null
            || !u.devkit.sha.equals(u.installedDevkitSha())) return;
        clearStagedDevkitLocked(u, null, "uptodate");
    }

    /** 预下载的工具包已被已装版本或升级后的 APK 钉子超越：直接丢弃清理，避免启动死循环与挡住检查新版 */
    static boolean dropStagedIfOutdatedLocked(Updater u) {
        Updater.requireLock(u);
        if (u.devkitLaunching || !"ready".equals(u.devkit.state)) return false;
        String tag = Updater.tagOf(u.devkit.base), floor = devkitFloor(u);
        if (!Updater.stagedDevkitOutdated(tag, floor)) return false;
        Log.i(Updater.TAG, "丢弃过期的待装工具包 " + tag + "（基线 " + floor + "）");
        clearStagedDevkitLocked(u, null, pinnedInstalled(u) ? "uptodate" : "unknown");
        return true;
    }

    /** 本 APK 绑定的那一版工具包的清单（assets/devkit-pin.json，打包时从 Release 的 devkit.lock.json 摘出来） */
    static JSONObject devkitPin(Context c) {
        try (InputStream in = c.getAssets().open("devkit-pin.json")) {
            return new JSONObject(new String(Updater.readAll(in), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    static String pinnedDevkitBase(Updater u) {
        try (InputStream in = u.ctx.getAssets().open("devkit-sources.txt")) {
            return new String(Updater.readAll(in), StandardCharsets.UTF_8).trim().split("\\s+")[0];
        } catch (Exception e) {
            return "";
        }
    }

    /** 装着的工具包就是本 APK 钉的那一版 */
    static boolean pinnedInstalled(Updater u) {
        JSONObject pin = devkitPin(u.ctx);
        JSONObject gz = pin == null ? null : pin.optJSONObject("gz");
        String have = u.installedDevkitSha();
        return gz != null && !have.isEmpty() && have.equals(gz.optString("sha256"));
    }

    /**
     * 本地工具包文件是哪一版：拿它的 sha256（gz 或 tar 都行）对已知清单 —— 本 APK 自带的钉子、刚查到的最新版、
     * GitHub 上最近几个 devkit-* 的 devkit.lock.json。认出来返回 {tag, base, target, compat, sha256(gz), tarSha256}；
     * 认不出（自己构建的、来路不明的、没网查不了）返回 null，由调用方决定要不要让用户硬装。
     */
    static JSONObject identifyDevkit(Updater u, String sha) {
        JSONObject pin = devkitPin(u.ctx);
        JSONObject hit = DevkitPlan.matchLock(pin, sha, pin != null ? pin.optString("base") : "");
        if (hit != null) return hit;
        // 整段有个总预算：网差时界面不能卡在「识别中」十几分钟、没法取消（0.6.9 审计 200-14-07）
        long deadline = System.nanoTime() + Updater.IDENTIFY_BUDGET_MS * 1_000_000L;
        try {
            String feedUrl = u.feedFor(Updater.REPO);
            UpdateFeed.FetchResult fr = UpdateFeed.fetchGitHub(
                feedUrl, UpdateFeed.staticFallbackFor(feedUrl, Updater.REPO), Updater.REPO,
                new File(u.env.home, ".cache/hachineo"), msLeft(deadline));
            if (fr.list == null) throw new IOException(fr.error != null ? fr.error : "empty feed");
            JSONArray rels = fr.list;
            int n = 0;
            for (int i = 0; i < rels.length() && n < 8; i++) {
                JSONObject r = rels.getJSONObject(i);
                String tag = r.optString("tag_name");
                if (r.optBoolean("draft") || !tag.startsWith("devkit-")) continue;
                n++;
                String base = DevkitPlan.releaseBaseUrl(Updater.REPO, tag);
                try {
                    // 线上清单要验过签才拿来认本地文件：只靠 TLS 的话，换掉清单就能让自制工具包显示成「已发布的版本」（审查 10-29 低8）
                    byte[] lb = Installer.httpGetSmall(base + "devkit.lock.json", msLeft(deadline));
                    if (!lockSigned(base, lb, deadline)) continue;
                    hit = DevkitPlan.matchLock(new JSONObject(new String(lb, StandardCharsets.UTF_8)), sha, base);
                    if (hit != null) return hit;
                } catch (Exception ignored) { /* 单个 release 拉取/验签失败时继续扫描下一条 */ }
                if (deadline - System.nanoTime() <= 0) {
                    Log.i(Updater.TAG, "identifyDevkit: 超过 " + Updater.IDENTIFY_BUDGET_MS / 1000 + " 秒没认出来，按认不出处理");
                    break;
                }
            }
        } catch (Exception e) {
            Log.i(Updater.TAG, "identifyDevkit: 查不了线上清单 " + e);
        }
        return null;
    }

    /** 预算还剩多少毫秒（至少 1）；已经用完就抛，让当前这一步直接放弃 */
    private static int msLeft(long deadline) throws IOException {
        long left = (deadline - System.nanoTime()) / 1_000_000L;
        if (left <= 0) throw new IOException("identify budget exhausted");
        return (int) Math.min(left, Integer.MAX_VALUE);
    }

    /** 能不能装到本 APK 上：包名对得上、接口版本一致。返回不能装的原因，能装返回 null */
    static String devkitIncompatible(Updater u, JSONObject id) {
        if (id == null) return null;
        if (!DevkitPlan.isCompatible(u.ctx.getPackageName(), Updater.DEVKIT_COMPAT, id.optString("target"), id.optInt("compat", 1))) {
            return UpdaterCodexHelper.devkitIncompatibleError(id.optString("tag"));
        }
        return null;
    }

    static String devkitFloor(Updater u) {
        JSONObject pin = devkitPin(u.ctx);
        return Updater.devkitFloorOf(Updater.tagOf(u.installedDevkitBase()), pin != null ? pin.optString("tag", "") : "");
    }

    /** 比基准 floor 旧的工具包要用户点头才装（和 Claude Code 降级同一个规矩）：不静默拒绝 —— 问了，用户不点就不装 */
    static boolean allowDevkitDowngrade(String tag, String floor, String who) {
        if (floor == null) return true;
        if (Priv.confirm(Tr.f("把开发工具包降级到 {0}（现在装的是 {1}）", tag, floor), who, "devkit:" + tag)) return true;
        Log.w(Updater.TAG, "用户没有允许把开发工具包降级到 " + tag);
        return false;
    }

    static void checkDevkit(Updater u, JSONArray rels) throws Exception {
        u.dropStagedIfInstalled();
        u.dropStagedIfOutdated();
        String best = null;
        for (int i = 0; i < rels.length(); i++) {
            JSONObject r = rels.getJSONObject(i);
            String tag = r.optString("tag_name");
            if (r.optBoolean("draft") || !tag.startsWith("devkit-")) continue;
            if (best == null || Updater.cmpVer(tag.substring(7), best.substring(7)) > 0) best = tag;
        }
        if (best == null) {
            u.markDevkitUpToDateIfIdleLocked();
            return;
        }
        // 不往回装：比已装的、比本 APK 钉的旧，一律当没有新版（审查 v0513b 低-21）
        String floor = devkitFloor(u);
        if (floor != null && Updater.cmpVer(best.substring(7), floor.substring(7)) < 0) {
            Log.w(Updater.TAG, "发布列表里最新的工具包 " + best + " 比 " + floor + " 旧，不装");
            u.markDevkitUpToDateIfIdleLocked();
            return;
        }
        synchronized (u) {
            // 正在下、正在装、正在校验，或者已下好一份不比 best 旧的等着装：别动它的文件、哈希与显示版本号
            String st0 = u.devkit.state;
            if ("verifying".equals(st0)) { u.recheckDevkit = true; return; } // 校验完再补查（见 verifyAsync）
            if ("downloading".equals(st0) || "installing".equals(st0) || u.devkitLaunching) return;
            if ("ready".equals(st0)) {
                if (Updater.stagedKeepsOver(Updater.tagOf(u.devkit.base), best)) {
                    u.devkit.latest = Updater.tagOf(u.devkit.base);
                    return;
                }
            } else {
                u.devkit.latest = best;
            }
        }
        String base = DevkitPlan.releaseBaseUrl(Updater.REPO, best);
        // 最新的就是 APK 钉的那版（常态：新工具包跟着新 APK 走）：校验值用 APK 自带的，不联网（群友 10-22）
        JSONObject pin = devkitPin(u.ctx), lock;
        byte[] lockBytes = null;
        if (pin != null && best.equals(pin.optString("tag")) && pin.optJSONObject("gz") != null) {
            lock = pin;
        } else {
            byte[][] got = new byte[1][];
            fetchDevkitFile(base, "devkit.lock.json", got, 0);
            lockBytes = got[0];
            lock = new JSONObject(new String(lockBytes, StandardCharsets.UTF_8));
        }
        if (!DevkitPlan.isCompatible(u.ctx.getPackageName(), Updater.DEVKIT_COMPAT, lock.optString("target"), lock.optInt("compat", 1))) {
            synchronized (u) {
                if (!u.devkitMoving() && !"verifying".equals(u.devkit.state) && !"ready".equals(u.devkit.state)) {
                    u.devkit.set("uptodate", UpdaterCodexHelper.devkitNeedsNewerAppError(best));
                }
            }
            return;
        }
        String sha = lock.getJSONObject("gz").getString("sha256");
        String have = u.installedDevkitSha();
        if (!have.isEmpty() && have.equals(sha)) {
            synchronized (u) {
                u.devkit.current = best;
                if (!"damaged".equals(u.devkit.state) && !u.devkitRepairLoopBlocked
                    && !u.devkitMoving() && !"verifying".equals(u.devkit.state) && !"ready".equals(u.devkit.state)) {
                    u.devkit.set("uptodate", ""); // 自检查出坏了/修复循环受阻：同一版本，等用户点修复或检查更新
                }
            }
            return;
        }
        // 先在局部变量完成全部网络拉取、计划投影与验签，再持锁原子提交，避免并发 apply 读到半截未验签计划或覆写在途任务
        DevkitPlan plan = buildDevkitPlan(u, base, best, lock, true);
        if (!plan.isModular() && lock != pin && !lockSigned(base, lockBytes, 0)) {
            throw new IOException(Tr.f("{0} 的工具包清单没核实成（签名对不上或没取到）；过会儿再检查更新", best));
        }
        String mb = plan.formattedSizeMb();
        String msg = have.isEmpty() && u.env.devkitReady() ? mb + Tr.t(" · 无法确认已装的是哪一版，建议更新一次") : mb;
        u.commitCheckPlanLocked(plan, msg);
    }

    static void markDevkitUpToDateIfIdleLocked(Updater u) {
        Updater.requireLock(u);
        if ("verifying".equals(u.devkit.state)) { u.recheckDevkit = true; return; }
        if (!"damaged".equals(u.devkit.state) && !u.devkitRepairLoopBlocked
            && !u.devkitLaunching && Updater.canOverwriteDevkitOnCheck(u.devkit.state)) {
            u.devkit.set("uptodate", "");
        }
    }

    /** 统一 devkit 计划投影（checkDevkit 与 repair 共用）：在锁外构造不可变 DevkitPlan，不触碰 devkit 状态字段 */
    static DevkitPlan buildDevkitPlan(Updater u, String base, String tag, JSONObject lock, boolean tryModules) throws Exception {
        DevkitPlan.ArchiveSpec spec = DevkitPlan.archiveFromLock(lock, base, tag, Installer.DEVKIT_MIRROR);
        return DevkitPlan.project(spec, u.env.files, tryModules ? computeModulesSnapshot(u, base) : null);
    }

    /** devkit 计划字段的唯一原子提交点（含模块→整包切换时清空旧模块字段；调用方已持 Updater 锁） */
    static void commitPlanLocked(Updater u, DevkitPlan plan, String state, String msg) {
        Updater.requireLock(u);
        u.devkit.latest = plan.tag;
        u.devkit.base = plan.base;
        u.devkit.sha = plan.sha;
        u.devkit.size = plan.size;
        u.devkit.tarSha = plan.tarSha;
        u.devkit.need = plan.need;
        u.devkit.url = plan.url;
        u.devkit.alt = plan.alt;
        u.devkit.file = plan.file;
        u.devkit.modules = plan.modulesBytes();
        u.devkit.modSha = plan.modSha();
        u.devkit.moduleIds = plan.moduleIds();
        u.setStagedFromPrefsLocked(false);
        u.devkit.set(state, msg);
    }

    static boolean commitCheckPlanLocked(Updater u, DevkitPlan plan, String msg) {
        Updater.requireLock(u);
        String stNow = u.devkit.state;
        if ("verifying".equals(stNow)) { u.recheckDevkit = true; return false; }
        if ("downloading".equals(stNow) || "installing".equals(stNow) || u.devkitLaunching) return false;
        if ("ready".equals(stNow)) {
            if (Updater.stagedKeepsOver(Updater.tagOf(u.devkit.base), plan.tag)) return false;
            clearStagedDevkitLocked(u, DevkitPlan.parseJsonBytesOrNull(plan.modulesBytes()), null);
        }
        commitPlanLocked(u, plan, "available", msg);
        return true;
    }

    static boolean commitRepairPlanLocked(Updater u, long expectedGen, DevkitPlan plan) {
        Updater.requireLock(u);
        if (expectedGen != u.devkitVerifyGen || !"downloading".equals(u.devkit.state) || !u.repairing) return false;
        commitPlanLocked(u, plan, "downloading", Tr.t("修复：重装 ") + plan.tag);
        return true;
    }

    /** 清掉待下载的工具包（地址、哈希、文件）：清单没核实成时用 */
    static void dropDevkitPlan(Updater u) {
        u.devkit.url = null;
        u.devkit.alt = null;
        u.devkit.sha = null;
        u.devkit.tarSha = null;
        u.devkit.base = null;
        u.devkit.file = null;
        u.devkit.modules = null;
        u.devkit.modSha = null;
        u.devkit.moduleIds = null;
    }

    /** devkit.lock.json 带了 ed25519 签名（devkit.lock.json.sig，和 modules.json 同一把钥匙）且验得过，
     *  而且签进去的 release 就是下载地址里的这个 tag —— 旧版清单连签名一起搬到新 tag 下冒充新版过不去（审查 10-29 中2） */
    static boolean lockSigned(String base, byte[] lockBytes, long deadline) {
        if (lockBytes == null) return false;
        try {
            String rel = new JSONObject(new String(lockBytes, StandardCharsets.UTF_8)).optString("release");
            if (rel.isEmpty() || !rel.equals(Updater.tagOf(base))) return false;
            byte[][] got = new byte[1][];
            fetchDevkitFile(base, "devkit.lock.json.sig", got, deadline);
            return Ed25519.verifyIndex(lockBytes, new String(got[0], StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /** 工具包 Release 里的小文件：先 GitHub，连不上换镜像（有镜像线路时） */
    static void fetchDevkitFile(String base, String name, byte[][] out, long deadline) throws IOException {
        try {
            out[0] = Installer.httpGetSmall(base + name, deadline == 0 ? 0 : msLeft(deadline));
        } catch (IOException e) {
            String mirror = Updater.devkitMirror(base, name);
            if (mirror == null) throw e;
            try { out[0] = Installer.httpGetSmall(mirror, deadline == 0 ? 0 : msLeft(deadline)); }
            catch (IOException e2) { throw new IOException(Tr.t("GitHub 和镜像都连不上：") + e.getMessage()); }
        }
    }

    /**
     * 这个 Release 有 modules.json（模块化）就改成按块装：要装哪些 = 现在已装的那些（整包用户 = 全部模块，一样不少）；
     * 下载量 / 占用按这些块重算。取不到 modules.json 就照旧装整包。
     */
    private static DevkitPlan.ModulesSnapshot computeModulesSnapshot(Updater u, String base) {
        try {
            byte[][] got = new byte[1][];
            fetchDevkitFile(base, "modules.json", got, 0);
            byte[] b = got[0];
            fetchDevkitFile(base, "modules.json.sig", got, 0);
            String sig = new String(got[0], StandardCharsets.UTF_8);
            if (!Ed25519.verifyIndex(b, sig)) { Log.w(Updater.TAG, "planModules: modules.json 签名对不上，按整包装"); return null; }
            JSONObject mj = new JSONObject(new String(b, StandardCharsets.UTF_8));
            if (!DevkitPlan.isCompatible(u.ctx.getPackageName(), Updater.DEVKIT_COMPAT, mj.optString("target"), mj.optInt("compat", 1))) {
                return null;
            }
            String sha = Installer.hex(MessageDigest.getInstance("SHA-256").digest(b));
            String tag = Updater.tagOf(base);
            JSONObject pin = mj.has("release") ? null : devkitPin(u.ctx);
            String pinModSha = (pin != null && pin.optJSONObject("modules") != null)
                ? pin.optJSONObject("modules").optString("sha256") : null;
            if (!DevkitPlan.isModulesReleaseAllowed(mj.has("release"), mj.optString("release"), tag, sha, pinModSha)) {
                Log.w(Updater.TAG, "planModules: modules.json 归属校验未通过（目标 " + tag + "）");
                return null;
            }
            List<String> ids = DevkitPlan.selectInstalledModuleIds(mj, new Installer(u.env, null).readModules(), u.env.usr);
            long[] totals = DevkitPlan.sumModuleSizes(Installer.moduleOrder(mj, ids));
            return DevkitPlan.modulesSnapshot(b, sha, ids, totals[0], totals[1], u.env.files, tag);
        } catch (Exception e) {
            Log.i(Updater.TAG, "planModules: 按整包装（" + e + "）");
            return null;
        }
    }
}
