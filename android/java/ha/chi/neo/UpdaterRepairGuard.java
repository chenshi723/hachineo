package ha.chi.neo;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * S2.1 工具包/受管组件「damaged -> 修复重装 -> 复检仍异常」死循环守卫：
 *   1. 同工件 24h 内最多自动修复 2 次（MAX_AUTO_REPAIRS_24H），触顶后阻断自动修复并保留显式手工入口；
 *   2. 时钟回拨、进程重启与设备重启均绝不赠送新修复次数（高水位墙钟 + 单调时钟 + bootId 联合判定）；
 *   3. 快检（full=false）绝不清除 full 失败证据、damaged 状态或修复次数；
 *   4. 回包写状态前先核对 vGen、taskId 与工件摘要，过期回包拒写；仅同代同摘要 full 校验通过才清零。
 */
final class UpdaterRepairGuard {
    private UpdaterRepairGuard() {}

    static final long REPAIR_LOOP_GUARD_MS = 24L * 3600L * 1000L;
    static final int MAX_AUTO_REPAIRS_24H = 2;
    static final int DEVKIT_DAMAGED_NOTIFY_ID = 22;
    private static final java.util.concurrent.atomic.AtomicLong VERIFY_TASK_SEQ = new java.util.concurrent.atomic.AtomicLong();
    private static final String CACHED_BOOT_ID = loadBootId();

    static final String PREF_REPAIR_SHA = "devkitLastRepairSha";
    static final String PREF_REPAIR_TAG = "devkitLastRepairTag";
    static final String PREF_REPAIR_AT = "devkitLastRepairAt";
    static final String PREF_REPAIR_VERIFY_FAIL_AT = "devkitRepairVerifyFailAt";
    static final String PREF_REPAIR_COUNT = "devkitRepairCount24h";
    static final String PREF_WINDOW_START_WALL = "devkitRepairWinWall";
    static final String PREF_WINDOW_START_MONO = "devkitRepairWinMono";
    static final String PREF_WINDOW_BOOT_ID = "devkitRepairWinBoot";
    static final String PREF_HIGH_WATER_WALL = "devkitRepairHighWaterWall";
    static final String PREF_FULL_FAIL_SHA = "devkitLastFullFailSha";
    static final String PREF_FULL_FAIL_TAG = "devkitLastFullFailTag";
    static final String PREF_FULL_FAIL_AT = "devkitLastFullFailAt";
    static final String PREF_FULL_FAIL_REASON = "devkitLastFullFailReason";

    record VerifyOutcome(
        boolean accepted,
        boolean clearedGuard,
        boolean preservedFullFailure,
        boolean autoRepairBlocked,
        boolean manualRepairAvailable,
        int repairCount,
        String reason
    ) {}

    static boolean sameDevkitIdentity(String curSha, String curTag, String repairSha, String repairTag) {
        boolean hasSha = curSha != null && !curSha.isEmpty() && repairSha != null && !repairSha.isEmpty();
        if (hasSha) return curSha.equals(repairSha);
        return curTag != null && !curTag.isEmpty() && curTag.equals(repairTag);
    }

    /** 兼容既有单测契约（单次修复即触发 24h 复检失败阻断）。 */
    static boolean isSameDevkitRepairLoop(
        String curSha, String curTag, String repairSha, String repairTag, long repairAt, long nowMs
    ) {
        if (repairAt <= 0L || nowMs < repairAt || (nowMs - repairAt) > REPAIR_LOOP_GUARD_MS) return false;
        return sameDevkitIdentity(curSha, curTag, repairSha, repairTag);
    }

    static boolean shouldBlockRepeatRepair(
        String planSha, String planTag, String repairSha, String repairTag,
        long repairAt, long verifyFailAt, long nowMs
    ) {
        if (verifyFailAt <= 0L || verifyFailAt < repairAt) return false;
        return isSameDevkitRepairLoop(planSha, planTag, repairSha, repairTag, repairAt, nowMs);
    }

    /** 快检通过绝不覆盖既有 damaged/error 状态；仅 full 校验通过才恢复为 uptodate。 */
    static String nextStateAfterVerify(String prevState, boolean full, boolean manifest, boolean ok, boolean repairLoop) {
        String prev = prevState == null ? "unknown" : prevState;
        if (!manifest) return full ? "damaged" : prev;
        if (!ok) return repairLoop ? "error" : "damaged";
        if (!full) return prev;
        return ("damaged".equals(prev) || "error".equals(prev)) ? "uptodate" : prev;
    }

    static int repairCountInWindow(
        SharedPreferences sp, String sha, String tag, long nowWallMs, long nowMonoMs, String bootId
    ) {
        if (sp == null) return 0;
        advanceHighWater(sp, nowWallMs);
        String recSha = sp.getString(PREF_REPAIR_SHA, "");
        String recTag = sp.getString(PREF_REPAIR_TAG, "");
        if (!sameDevkitIdentity(sha, tag, recSha, recTag)) return 0;
        if (isWindowExpired(sp, nowWallMs, nowMonoMs, bootId)) return 0;
        return Math.max(0, sp.getInt(PREF_REPAIR_COUNT, 0));
    }

    static boolean canAutoRepair(
        SharedPreferences sp, String sha, String tag, long nowWallMs, long nowMonoMs, String bootId
    ) {
        return repairCountInWindow(sp, sha, tag, nowWallMs, nowMonoMs, bootId) < MAX_AUTO_REPAIRS_24H;
    }

    static void recordRepairAttempt(
        SharedPreferences sp, String sha, String tag, boolean manual, long nowWallMs, long nowMonoMs, String bootId
    ) {
        if (sp == null) return;
        long hw = advanceHighWater(sp, nowWallMs);
        String recSha = sp.getString(PREF_REPAIR_SHA, "");
        String recTag = sp.getString(PREF_REPAIR_TAG, "");
        boolean same = sameDevkitIdentity(sha, tag, recSha, recTag);
        boolean expired = !same || isWindowExpired(sp, nowWallMs, nowMonoMs, bootId);
        int prevCount = expired ? 0 : Math.max(0, sp.getInt(PREF_REPAIR_COUNT, 0));
        long winWall = expired ? Math.max(nowWallMs, hw) : sp.getLong(PREF_WINDOW_START_WALL, Math.max(nowWallMs, hw));
        long winMono = expired ? nowMonoMs : sp.getLong(PREF_WINDOW_START_MONO, nowMonoMs);
        String winBoot = expired ? nonNull(bootId) : sp.getString(PREF_WINDOW_BOOT_ID, nonNull(bootId));
        int nextCount = manual ? prevCount : (prevCount + 1);
        sp.edit()
            .putString(PREF_REPAIR_SHA, nonNull(sha))
            .putString(PREF_REPAIR_TAG, nonNull(tag))
            .putLong(PREF_REPAIR_AT, Math.max(nowWallMs, hw))
            .putInt(PREF_REPAIR_COUNT, nextCount)
            .putLong(PREF_WINDOW_START_WALL, winWall)
            .putLong(PREF_WINDOW_START_MONO, winMono)
            .putString(PREF_WINDOW_BOOT_ID, winBoot)
            .putLong(PREF_HIGH_WATER_WALL, hw)
            .remove(PREF_REPAIR_VERIFY_FAIL_AT)
            .apply();
    }

    static VerifyOutcome recordVerifyResult(
        SharedPreferences sp,
        long currentVGen,
        long resultVGen,
        String sha,
        String tag,
        String taskId,
        String expectedTaskId,
        boolean full,
        boolean passed,
        String reason,
        long nowWallMs,
        long nowMonoMs,
        String bootId
    ) {
        int curCount = sp != null ? repairCountInWindow(sp, sha, tag, nowWallMs, nowMonoMs, bootId) : 0;
        if (resultVGen != currentVGen) {
            return new VerifyOutcome(false, false, hasPersistedFullFail(sp, sha, tag), curCount >= MAX_AUTO_REPAIRS_24H, true, curCount, "stale_vgen");
        }
        if (expectedTaskId != null && !expectedTaskId.isEmpty() && !expectedTaskId.equals(taskId)) {
            return new VerifyOutcome(false, false, hasPersistedFullFail(sp, sha, tag), curCount >= MAX_AUTO_REPAIRS_24H, true, curCount, "stale_task");
        }
        if (sp == null) {
            return new VerifyOutcome(true, full && passed, false, false, true, 0, nonNull(reason));
        }
        long hw = advanceHighWater(sp, nowWallMs);
        boolean hadFullFail = hasPersistedFullFail(sp, sha, tag);
        if (!full) {
            // 快检绝不清除 full 失败证据或修复次数
            boolean blocked = curCount >= MAX_AUTO_REPAIRS_24H;
            return new VerifyOutcome(true, false, hadFullFail, blocked, true, curCount, passed ? "" : nonNull(reason));
        }
        if (passed) {
            String storedSha = sp.getString(PREF_REPAIR_SHA, "");
            if (storedSha.isEmpty()) storedSha = sp.getString(PREF_FULL_FAIL_SHA, "");
            if (!storedSha.isEmpty() && (sha == null || sha.isEmpty() || !storedSha.equals(sha))) {
                boolean blocked = curCount >= MAX_AUTO_REPAIRS_24H;
                return new VerifyOutcome(true, false, hadFullFail, blocked, true, curCount, "digest_mismatch");
            }
            clearGuardPreserveClock(sp, hw);
            return new VerifyOutcome(true, true, false, false, true, 0, "");
        }
        sp.edit()
            .putString(PREF_FULL_FAIL_SHA, nonNull(sha))
            .putString(PREF_FULL_FAIL_TAG, nonNull(tag))
            .putLong(PREF_FULL_FAIL_AT, Math.max(nowWallMs, hw))
            .putString(PREF_FULL_FAIL_REASON, nonNull(reason))
            .putLong(PREF_REPAIR_VERIFY_FAIL_AT, Math.max(nowWallMs, hw))
            .putLong(PREF_HIGH_WATER_WALL, hw)
            .apply();
        boolean blocked = curCount >= MAX_AUTO_REPAIRS_24H;
        return new VerifyOutcome(true, false, true, blocked, true, curCount, nonNull(reason));
    }

    static void onApplyDone(SharedPreferences sp, boolean repairing, String sha, String tag, long nowMs) {
        onApplyDone(null, sp, repairing, sha, tag, nowMs);
    }

    static void onApplyDone(Context ctx, SharedPreferences sp, boolean repairing, String sha, String tag, long nowMs) {
        if (sp != null) {
            if (repairing) {
                recordRepairAttempt(sp, sha, tag, false, nowMs, monoMs(), currentBootId());
            } else {
                clear(sp);
            }
        }
        cancelDamagedNotification(ctx);
    }

    static void clear(SharedPreferences sp) {
        if (sp == null) return;
        clearGuardPreserveClock(sp, sp.getLong(PREF_HIGH_WATER_WALL, 0L));
    }

    static void clear(Context ctx, SharedPreferences sp) {
        clear(sp);
        cancelDamagedNotification(ctx);
    }

    private static void clearGuardPreserveClock(SharedPreferences sp, long highWater) {
        SharedPreferences.Editor ed = sp.edit()
            .remove(PREF_REPAIR_SHA)
            .remove(PREF_REPAIR_TAG)
            .remove(PREF_REPAIR_AT)
            .remove(PREF_REPAIR_VERIFY_FAIL_AT)
            .remove(PREF_REPAIR_COUNT)
            .remove(PREF_WINDOW_START_WALL)
            .remove(PREF_WINDOW_START_MONO)
            .remove(PREF_WINDOW_BOOT_ID)
            .remove(PREF_FULL_FAIL_SHA)
            .remove(PREF_FULL_FAIL_TAG)
            .remove(PREF_FULL_FAIL_AT)
            .remove(PREF_FULL_FAIL_REASON);
        if (highWater > 0L) ed.putLong(PREF_HIGH_WATER_WALL, highWater);
        ed.apply();
    }

    static void cancelDamagedNotification(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(DEVKIT_DAMAGED_NOTIFY_ID);
        } catch (Exception ignored) { /* 取消损坏通知失败忽略 */ }
    }

    static String nextTaskId(long vGen) {
        return "verify-" + vGen + "-" + VERIFY_TASK_SEQ.incrementAndGet();
    }

    static boolean canCommitVerify(
        long startedGen, long currentGen, String currentState, String taskId, String expectedTaskId
    ) {
        if (startedGen != currentGen || !"verifying".equals(currentState)) return false;
        return expectedTaskId == null || expectedTaskId.isEmpty() || expectedTaskId.equals(taskId);
    }

    static boolean onVerifyResult(
        SharedPreferences sp, boolean full, String curSha, String curTag, JSONObject v
    ) throws JSONException {
        return onVerifyResult(sp, full, curSha, curTag, v, 0L, 0L, "", "");
    }

    static boolean onVerifyResult(
        SharedPreferences sp, boolean full, String curSha, String curTag, JSONObject v,
        long resultVGen, long currentVGen, String taskId, String expectedTaskId
    ) throws JSONException {
        if (resultVGen != currentVGen) return false;
        if (expectedTaskId != null && !expectedTaskId.isEmpty() && !expectedTaskId.equals(taskId)) return false;
        if (v == null) return false;
        long verifiedAt = System.currentTimeMillis();
        long mono = monoMs();
        String bootId = currentBootId();
        v.put("full", full).put("at", verifiedAt);
        boolean manifest = v.optBoolean("manifest");
        int nBad = v.optInt("missing") + v.optInt("changed");
        if (manifest && nBad == 0) {
            if (full) {
                VerifyOutcome out = recordVerifyResult(
                    sp, currentVGen, resultVGen, curSha, curTag, taskId, expectedTaskId,
                    true, true, "", verifiedAt, mono, bootId);
                if (!out.clearedGuard()) v.put("preservedFullFailure", true);
            } else if (hasPersistedFullFail(sp, curSha, curTag)) {
                v.put("preservedFullFailure", true);
            }
            return false;
        }
        if (!manifest || nBad <= 0 || sp == null) return false;
        boolean loop = !canAutoRepair(sp, curSha, curTag, verifiedAt, mono, bootId)
            || isSameDevkitRepairLoop(curSha, curTag,
                sp.getString(PREF_REPAIR_SHA, ""), sp.getString(PREF_REPAIR_TAG, ""),
                sp.getLong(PREF_REPAIR_AT, 0L), verifiedAt);
        if (full) {
            recordVerifyResult(
                sp, currentVGen, resultVGen, curSha, curTag, taskId, expectedTaskId,
                true, false, "damaged", verifiedAt, mono, bootId);
        } else if (loop) {
            sp.edit().putLong(PREF_REPAIR_VERIFY_FAIL_AT, Math.max(verifiedAt, advanceHighWater(sp, verifiedAt))).apply();
        }
        if (loop) v.put("repairLoopBlocked", true);
        return loop;
    }

    static String formatVerifyBadMsg(JSONObject v, boolean repairLoop) {
        String badSummary = (v.optInt("missing") > 0 ? Tr.f("缺 {0} 个文件", v.optInt("missing")) : "")
            + (v.optInt("missing") > 0 && v.optInt("changed") > 0 ? "、" : "")
            + (v.optInt("changed") > 0 ? Tr.f("{0} 个文件内容不对", v.optInt("changed")) : "");
        return repairLoop
            ? badSummary + Tr.t("（刚修复同一版本后仍异常，已暂停自动重复修复；请检查更新或导出诊断包）")
            : badSummary + Tr.t("，点修复重装同一版本");
    }

    static void logVerifyLedger(
        Env env, boolean full, boolean manifest, int nBad,
        String installedTag, boolean repairLoop, JSONObject v
    ) throws JSONException {
        Ledger.add(env, "verify", manifest && nBad == 0,
            (full ? Tr.t("完整校验") : Tr.t("快速自检")) + Tr.t("：") + (!manifest ? Tr.t("没有文件清单，无法核对")
                : nBad == 0 ? Tr.f("{0} 个文件完好", v.optInt("total"))
                : Tr.f("缺 {0} 个、内容不对 {1} 个", v.optInt("missing"), v.optInt("changed"))),
            new JSONObject().put("installed", installedTag).put("total", v.optInt("total"))
                .put("missing", v.optInt("missing")).put("changed", v.optInt("changed"))
                .put("repairLoopBlocked", repairLoop).put("samples", v.optJSONArray("samples")));
    }

    static void notifyOrCancelDamaged(
        Context ctx, String channelId, boolean full, boolean manifest, int nBad, boolean repairLoop, JSONObject v
    ) {
        if (repairLoop || (full && manifest && nBad == 0)) {
            cancelDamagedNotification(ctx);
        } else if (!full && manifest && nBad > 0 && ctx != null && v != null) {
            try {
                NotificationManager nm = ctx.getSystemService(NotificationManager.class);
                if (nm == null) return;
                String text = Tr.f("开发工具包缺了 {0} 个文件。点此打开设置修复（重装同一版本，你自己装的 pip / npm 包会保留）", v.optInt("missing"));
                PendingIntent pi = PendingIntent.getActivity(ctx, 23,
                    new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                nm.notify(DEVKIT_DAMAGED_NOTIFY_ID, new Notification.Builder(ctx, channelId)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(Tr.t("开发工具包不完整"))
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setContentIntent(pi).setAutoCancel(true).build());
            } catch (Exception ignored) { /* 发送损坏通知失败忽略 */ }
        }
    }

    static boolean blockIfRepeatRepair(
        SharedPreferences sp, Env env, String sha, String tag, JSONObject r
    ) throws JSONException {
        long now = System.currentTimeMillis();
        boolean blocked = sp != null && (!canAutoRepair(sp, sha, tag, now, monoMs(), currentBootId())
            || shouldBlockRepeatRepair(sha, tag,
                sp.getString(PREF_REPAIR_SHA, ""), sp.getString(PREF_REPAIR_TAG, ""),
                sp.getLong(PREF_REPAIR_AT, 0L), sp.getLong(PREF_REPAIR_VERIFY_FAIL_AT, 0L), now));
        if (!blocked) return false;
        String msg = Tr.f("{0} 刚修复过仍校验异常，不再重复下载同一版本；请检查更新或导出诊断包", tag);
        Ledger.add(env, "repair", false, msg, new JSONObject().put("sha256", sha).put("repairLoopBlocked", true));
        r.put("ok", false).put("repairLoopBlocked", true).put("message", msg);
        return true;
    }

    private static long monoMs() {
        try {
            return android.os.SystemClock.elapsedRealtime();
        } catch (Throwable stubOrErr) {
            return System.nanoTime() / 1_000_000L;
        }
    }

    private static long advanceHighWater(SharedPreferences sp, long nowWallMs) {
        long prev = sp.getLong(PREF_HIGH_WATER_WALL, 0L);
        if (nowWallMs > prev) {
            sp.edit().putLong(PREF_HIGH_WATER_WALL, nowWallMs).apply();
            return nowWallMs;
        }
        return prev;
    }

    private static boolean isWindowExpired(SharedPreferences sp, long nowWallMs, long nowMonoMs, String bootId) {
        long hw = sp.getLong(PREF_HIGH_WATER_WALL, 0L);
        // 墙钟回拨绝不放行新窗口
        if (hw > 0L && nowWallMs < hw) return false;
        long winWall = sp.getLong(PREF_WINDOW_START_WALL, 0L);
        if (winWall <= 0L) return true;
        long winMono = sp.getLong(PREF_WINDOW_START_MONO, -1L);
        String winBoot = sp.getString(PREF_WINDOW_BOOT_ID, "");
        boolean sameBoot = !winBoot.isEmpty() && winBoot.equals(nonNull(bootId));
        if (sameBoot && winMono >= 0L && nowMonoMs >= winMono) {
            return (nowMonoMs - winMono) >= REPAIR_LOOP_GUARD_MS && (nowWallMs - winWall) >= REPAIR_LOOP_GUARD_MS;
        }
        // 跨重启：单调时钟归零，必须满足高水位未回拨且真实墙钟跨越 24h
        return (nowWallMs - winWall) >= REPAIR_LOOP_GUARD_MS;
    }

    private static boolean hasPersistedFullFail(SharedPreferences sp, String sha, String tag) {
        if (sp == null) return false;
        if (sp.getLong(PREF_FULL_FAIL_AT, 0L) <= 0L) return false;
        String fSha = sp.getString(PREF_FULL_FAIL_SHA, "");
        String fTag = sp.getString(PREF_FULL_FAIL_TAG, "");
        if (fSha.isEmpty() && fTag.isEmpty()) return true;
        return sameDevkitIdentity(sha, tag, fSha, fTag);
    }

    private static String currentBootId() {
        return CACHED_BOOT_ID;
    }

    private static String loadBootId() {
        try {
            java.io.File f = new java.io.File("/proc/sys/kernel/random/boot_id");
            if (f.isFile()) return new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) { /* 无法读取 boot_id 时退回空串 */ }
        return "";
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
