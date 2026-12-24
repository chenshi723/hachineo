package ha.chi.neo;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/**
 * Priv 的 Shizuku / Sui Binder 生命周期、跨 Binder 进程存活/等待、后台保活增强与状态聚合助手。
 * 从 Priv.java 拆出以控制根包单文件体积，所有对外入口仍由 Priv 暴露并保持锁语义不变。
 */
final class PrivBinderHelper {
    static volatile boolean sui;
    static volatile String lastPermission = "";

    private static volatile long verifiedAt;
    private static volatile boolean verifiedOk;
    private static volatile long verifyGen;
    private static final Object VERIFY_LOCK = new Object();
    private static boolean verifyInFlight;

    private PrivBinderHelper() {}

    static void initListeners(Context ctx) {
        // Sui（Magisk / KernelSU 模块，提供和 Shizuku 一样的接口，但没有 Shizuku 管理器应用）：先认它，binder 由 Sui 直接递过来（#112）
        try { sui = rikka.sui.Sui.init(ctx.getPackageName()); } catch (Throwable t) { sui = false; }
        if (sui) Log.i(Priv.TAG, "检测到 Sui");
        Shizuku.addBinderReceivedListenerSticky(() -> {
            invalidateVerified();
            Log.i(Priv.TAG, "Shizuku binder 到手 uid=" + safeUid());
            if (Consent.on(ctx, Consent.KEEPALIVE) && granted()) {
                new Thread(() -> keepAlive(ctx, true), "keepalive").start();
            }
        });
        Shizuku.addBinderDeadListener(() -> { invalidateVerified(); Log.w(Priv.TAG, "Shizuku binder 断了"); });
        Shizuku.addRequestPermissionResultListener((code, result) -> {
            invalidateVerified();
            lastPermission = result == PackageManager.PERMISSION_GRANTED ? "granted" : "denied";
            ShizukuSetup.get(ctx).onPermission(result == PackageManager.PERMISSION_GRANTED);
            if (result == PackageManager.PERMISSION_GRANTED && Consent.on(ctx, Consent.KEEPALIVE)) {
                new Thread(() -> keepAlive(ctx, true), "keepalive").start();
            }
        });
    }

    static boolean sui() { return sui; }

    static boolean installed(Context ctx) {
        if (sui) return true;
        try { ctx.getPackageManager().getPackageInfo(Priv.MANAGER, 0); return true; }
        catch (Exception e) { return false; }
    }

    static boolean running() {
        try { return Shizuku.pingBinder(); } catch (Throwable t) { return false; }
    }

    static boolean granted() {
        try { return running() && !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED; }
        catch (Throwable t) { return false; }
    }

    static long monoMs() {
        try { return android.os.SystemClock.elapsedRealtime(); }
        catch (Throwable t) { return System.nanoTime() / 1_000_000L; }
    }

    static void invalidateVerified() {
        synchronized (VERIFY_LOCK) {
            verifyGen++;
            verifiedAt = 0;
            verifiedOk = false;
        }
    }

    /**
     * 实测：真起一个进程跑 id -u。Shizuku 客户端库会缓存"已授权"（在 Shizuku 里撤销后我们这边不刷新），
     * 设置页显示的"已就绪"以它为准。结果缓存 10 秒，设置页 1.5 秒一轮的刷新不至于狂起进程。
     */
    static boolean verified() {
        if (!granted()) return false;
        long ttl = verifiedOk ? 10_000L : 1_500L;
        if (verifiedAt > 0 && monoMs() - verifiedAt < ttl) return verifiedOk;
        long gen0;
        synchronized (VERIFY_LOCK) {
            ttl = verifiedOk ? 10_000L : 1_500L;
            if (verifiedAt > 0 && monoMs() - verifiedAt < ttl) return verifiedOk;
            if (verifyInFlight) {
                long deadline = System.nanoTime() + 3500_000_000L;
                while (verifyInFlight) {
                    long rem = (deadline - System.nanoTime()) / 1_000_000L;
                    if (rem <= 0) return false;
                    try { VERIFY_LOCK.wait(rem); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return false; }
                }
                return verifiedOk;
            }
            verifyInFlight = true;
            gen0 = verifyGen;
        }
        boolean ok = false;
        try {
            String[] r = runProcessWithTimeout(new String[]{"/system/bin/id", "-u"}, 3000);
            ok = "0".equals(r[0]) && (r[1].equals("2000") || r[1].equals("0"));
        } catch (Throwable t) { ok = false; }
        finally {
            synchronized (VERIFY_LOCK) {
                if (verifyGen == gen0) {
                    verifiedOk = ok;
                    verifiedAt = monoMs();
                }
                verifyInFlight = false;
                VERIFY_LOCK.notifyAll();
            }
        }
        return ok;
    }

    /**
     * ShizukuRemoteProcess 不重写 Process.waitFor(long, TimeUnit) 与 isAlive()；
     * 而 java.lang.Process 默认实现轮询 exitValue() 时只捕获 IllegalThreadStateException。
     * 跨 Android Binder 后服务端抛的 IllegalThreadStateException("process hasn't exited")
     * 会反序列化成父类 IllegalArgumentException("process hasn't exited")，导致标准带参 waitFor/isAlive 当场误炸。
     */
    static boolean isBinderNotExited(Throwable t) {
        if (!(t instanceof IllegalArgumentException)) return false;
        String m = t.getMessage();
        return m != null && (m.contains("hasn't exited") || m.contains("has not exited"));
    }

    static boolean processAlive(java.lang.Process p) {
        if (p == null) return false;
        try {
            Method m = p.getClass().getMethod("alive");
            m.setAccessible(true);
            return Boolean.TRUE.equals(m.invoke(p));
        } catch (NoSuchMethodException ignored) {
            // 非 ShizukuRemoteProcess 时回退标准 exitValue 检查
        } catch (java.lang.reflect.InvocationTargetException e) {
            return isBinderNotExited(e.getTargetException());
        } catch (Throwable ignored) {
            return false;
        }
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        } catch (IllegalArgumentException e) {
            if (isBinderNotExited(e)) return true;
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean waitProcess(java.lang.Process p, long timeoutMs) throws InterruptedException {
        if (p == null) return false;
        long waitMs = Math.max(0L, timeoutMs);
        long deadline = System.nanoTime() + waitMs * 1_000_000L;
        try {
            Method m = p.getClass().getMethod("waitForTimeout", long.class, java.util.concurrent.TimeUnit.class);
            m.setAccessible(true);
            return Boolean.TRUE.equals(m.invoke(p, waitMs, java.util.concurrent.TimeUnit.MILLISECONDS));
        } catch (NoSuchMethodException ignored) {
            // 非 ShizukuRemoteProcess 时回退轮询 exitValue
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getTargetException();
            if (cause instanceof InterruptedException) throw (InterruptedException) cause;
            if (!isBinderNotExited(cause)) {
                throw (cause instanceof RuntimeException) ? (RuntimeException) cause : new RuntimeException(cause);
            }
        } catch (IllegalAccessException ignored) {
            // 反射访问受限时回退轮询
        }
        while (true) {
            try {
                p.exitValue();
                return true;
            } catch (IllegalThreadStateException e) {
                // 仍在运行
            } catch (IllegalArgumentException e) {
                if (!isBinderNotExited(e)) throw e;
            }
            long remNs = deadline - System.nanoTime();
            if (remNs <= 0) return false;
            Thread.sleep(Math.min(Math.max(1L, remNs / 1_000_000L), 50L));
        }
    }

    /** 带超时的短命令执行并确保流关闭与僵死进程回收，防止 Shizuku 僵死时线程/FD 泄漏 */
    static String[] runProcessWithTimeout(String[] argv, long timeoutMs) {
        java.lang.Process p = null;
        try {
            p = newProcess(argv, null, "/");
            try { p.getOutputStream().close(); } catch (Throwable ignored) { /* 立即关闭子进程 stdin */ }
            final java.lang.Process fp = p;
            final String[] out = { "" };
            Thread rd = new Thread(() -> {
                try (InputStream in = fp.getInputStream()) {
                    out[0] = new String(PrivIo.readAll(in), StandardCharsets.UTF_8).trim();
                } catch (Throwable ignored) { /* 读取异常由退出码体现 */ }
            }, "priv-read");
            rd.setDaemon(true);
            rd.start();
            boolean finished = waitProcess(p, timeoutMs);
            if (!finished) {
                if (processAlive(p)) { try { p.destroy(); } catch (Throwable ignored) { /* 超时强杀 */ } }
                try { p.getInputStream().close(); } catch (Throwable ignored) { /* 解除阻塞读 */ }
                rd.join(500);
                return new String[]{"-", "timeout"};
            }
            rd.join(1000);
            return new String[]{String.valueOf(p.exitValue()), out[0]};
        } catch (Throwable t) {
            if (p != null) { try { p.destroy(); } catch (Throwable ignored) { /* 异常清理子进程 */ } }
            return new String[]{"-", String.valueOf(t)};
        }
    }

    static int safeUid() { try { return Shizuku.getUid(); } catch (Throwable t) { return -1; } }

    static JSONObject status(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        boolean ins = installed(ctx), run = ins && running(), ok = run && verified();
        o.put("state", !ins ? "not_installed" : !run ? "not_running" : !ok ? "no_permission" : "ok");
        o.put("installed", ins);
        o.put("sui", sui);
        String noAskValue = PrivAuthGate.activeNoAskValue(ctx);
        o.put("noask", noAskValue != null);
        if (noAskValue != null) {
            o.put("noaskUntil", NoAskDuration.until(noAskValue));
            int minutes = NoAskDuration.minutes(noAskValue);
            if (minutes > 0) o.put("noaskMinutes", minutes);
        }
        JSONArray durations = new JSONArray();
        for (int minutes : NoAskDuration.options()) {
            durations.put(new JSONObject().put("minutes", minutes).put("label", PrivAuthGate.noAskDurationLabel(minutes)));
        }
        o.put("noaskDurations", durations);
        o.put("running", run);
        o.put("granted", ok);
        if (run) {
            try { o.put("version", Shizuku.getVersion()); } catch (Throwable ignored) { /* Shizuku 断连时忽略版本号 */ }
            o.put("uid", safeUid());     // 2000 = adb 方式启动，0 = root 方式
        }
        o.put("keepalive", Consent.on(ctx, Consent.KEEPALIVE));
        o.put("lastPermission", lastPermission);
        ShizukuSetup.get(ctx).put(o);
        SharedPreferences bg = ctx.getSharedPreferences("bg", Context.MODE_PRIVATE);
        o.put("frozen", new JSONObject().put("at", bg.getLong("frozenAt", 0)).put("ms", bg.getLong("frozenMs", 0))
            .put("count", bg.getInt("frozenCount", 0)).put("vendor", Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT)));
        return o;
    }

    /** Shizuku.newProcess 在 13.x 里是 private（官方想让人改用 UserService），
     *  但它正是 rish 用的那条路，最直接；反射拿出来用。 */
    static java.lang.Process newProcess(String[] argv, String[] envp, String dir) throws Exception {
        Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        return (java.lang.Process) m.invoke(null, argv, envp, dir);
    }

    /**
     * 把界面叫回前台（官方账户登录在浏览器里授权完，回调落在 claude 的托管页上，用户不知道该回哪）。
     * 安卓 10 起后台不许直接起 Activity：有 Shizuku 就以 shell 身份 am start（不受这条限制）；
     * 没有就弹一条高优先级通知，点一下回来。返回走的是哪条路
     */
    static String toFront(Context ctx, String text) {
        String cmp = ctx.getPackageName() + "/" + MainActivity.class.getName();
        // am start 成功时也有输出（Starting: Intent …），按退出码和有没有报错判断（11-04 报告 A3：以前看输出是否为空，恒走通知）
        if (running() && granted() && amStarted(runRc("am start --activity-reorder-to-front -n " + cmp))) return "shizuku";
        android.app.NotificationManager nm = ctx.getSystemService(android.app.NotificationManager.class);
        nm.createNotificationChannel(new android.app.NotificationChannel("front", Tr.t("回到应用"), android.app.NotificationManager.IMPORTANCE_HIGH));
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(ctx, 41,
            new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(41, new android.app.Notification.Builder(ctx, "front")
            .setSmallIcon(android.R.drawable.ic_secure)
            .setContentTitle(text == null || text.isEmpty() ? EngineMeta.currentAppLabel() : text)
            .setContentText(Tr.f("点此回到 {0}", EngineMeta.currentAppLabel()))
            .setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(120_000).build());
        return "notification";
    }

    /** runRc 的结果（退出码起不来是 "-"，记 -1）交给 PrivRules 判断 am start 成没成 */
    static boolean amStarted(String[] r) { return PrivRules.amStarted("-".equals(r[0]) ? -1 : Integer.parseInt(r[0]), r[1]); }

    /** 跑一条命令拿全部输出（内部用：保活设置） */
    static String run(String cmd) { return run(cmd, 15_000); }
    static String run(String cmd, long timeoutMs) {
        String[] r = runRc(cmd, timeoutMs);
        return r[0].equals("0") ? r[1] : r[0].equals("-") ? Tr.t("[失败] ") + r[1] : "[rc=" + r[0] + "] " + r[1];
    }

    /** 同上，退出码单独给：{退出码（起不来或超时是 "-"）, 输出} */
    static String[] runRc(String cmd) { return runRc(cmd, 15_000); }
    static String[] runRc(String cmd, long timeoutMs) {
        return runProcessWithTimeout(new String[]{"/system/bin/sh", "-c", cmd + " 2>&1"}, timeoutMs);
    }

    static String pipeInstall(Context ctx, File apk, boolean reopenUi, String version) {
        byte[] rb = new byte[8]; new java.security.SecureRandom().nextBytes(rb);
        String tag = ctx.getPackageName().replace('.', '_') + "-" + Installer.hex(rb);
        String stageApk = "/data/local/tmp/upd-" + tag + ".apk", stageLog = "/data/local/tmp/upd-" + tag + ".log";
        return PrivIo.pipeInstall(ctx, apk, reopenUi, version, stageApk, stageLog);
    }

    // ── 后台保活增强 ─────────────────────────────────────────────────────
    /**
     * 安卓 12+ 的"幽灵进程"限制：所有应用的子进程合计超过 32 个就开始杀 —— claude、bash、node、
     * 编译器全是子进程，一次并行构建就可能被收割。另有电池白名单、后台运行限制、待机分组。
     * 这些都要 shell 权限才改得动，所以放在 Shizuku 后面，并且只在用户点了开关之后做。
     */
    static String[] keepAliveOn(Context ctx) {
        String pkg = ctx.getPackageName();
        return new String[]{
            "device_config set_sync_disabled_for_tests persistent; device_config put activity_manager max_phantom_processes 2147483647",
            "settings put global settings_enable_monitor_phantom_procs false",
            "dumpsys deviceidle whitelist +" + pkg,
            "cmd appops set " + pkg + " RUN_IN_BACKGROUND allow; cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow",
            "am set-standby-bucket " + pkg + " active",
        };
    }

    static String siblingPackage(boolean codex) { return codex ? "ha.chi.neo" : "ha.chi.codnexture"; }
    static String siblingAppLabel(boolean codex) { return codex ? "HachiNeo" : "Codnexture"; }

    private static boolean isSiblingInstalled(Context c) {
        if (c == null) return false;
        try { c.getPackageManager().getPackageInfo(siblingPackage(EngineMeta.currentIsCodex()), 0); return true; }
        catch (Exception ignored) { /* 兄弟应用未安装 */ return false; }
    }

    static String[][] keepAliveOffSteps(boolean siblingInstalled) {
        if (siblingInstalled) return new String[0][];
        return new String[][]{
            {Tr.t("恢复幽灵进程上限"), "device_config delete activity_manager max_phantom_processes; device_config set_sync_disabled_for_tests none"},
            {Tr.t("恢复幽灵进程监控"), "settings delete global settings_enable_monitor_phantom_procs"},
        };
    }

    static JSONObject keepAlive(Context ctx, boolean on) {
        JSONObject r = new JSONObject();
        // 关：先撤同意（以后不再自动打开）；若兄弟应用共存则保留全局幽灵进程标记，避免误伤对方保活（C4-P1-06）
        if (!on) Consent.revoke(ctx, Consent.KEEPALIVE);
        boolean siblingInstalled = !on && isSiblingInstalled(ctx);
        if (siblingInstalled) {
            try {
                boolean cx = EngineMeta.currentIsCodex();
                String msg = Tr.f("已关闭本应用的保活增强；检测到 {0} 也在设备上，已保留全局幽灵进程设置以免影响它。", siblingAppLabel(cx));
                JSONArray arr = new JSONArray().put(new JSONObject().put("step", Tr.t("保留全局幽灵进程设置")).put("ok", true).put("out", msg));
                r.put("ok", true).put("preservedForSibling", true).put("siblingPackage", siblingPackage(cx)).put("steps", arr).put("message", msg);
            } catch (Exception ignored) { /* JSONObject 拼装异常忽略 */ }
            Log.i(Priv.TAG, "保活增强 关（共存保留全局设置）：" + r);
            return r;
        }
        if (!granted()) {
            try { r.put("ok", false).put("message", Tr.t("Shizuku 未就绪或未授权")); }
            catch (Exception ignored) { /* JSONObject 拼装异常忽略 */ }
            return r;
        }
        String[] k = keepAliveOn(ctx);
        String[][] steps = on ? new String[][]{
            {Tr.t("幽灵进程上限"), k[0]},
            {Tr.t("关闭幽灵进程监控"), k[1]},
            {Tr.t("电池白名单"), k[2]},
            {Tr.t("允许后台运行"), k[3]},
            {Tr.t("待机分组设为活跃"), k[4]},
        } : keepAliveOffSteps(false);
        // 每一步看退出码：中途 Shizuku 断了、某条命令被 ROM 拒了，不能报「已恢复」（GHSA-7wwv）
        try {
            JSONArray arr = new JSONArray();
            List<String> bad = new ArrayList<>();
            for (String[] s : steps) {
                String[] x = runRc(s[1]);
                boolean ok = x[0].equals("0");
                if (!ok) bad.add(s[0]);
                arr.put(new JSONObject().put("step", s[0]).put("ok", ok).put("out", (ok ? "" : "[rc=" + x[0] + "] ") + x[1]));
            }
            r.put("ok", bad.isEmpty()).put("steps", arr);
            if (!bad.isEmpty()) r.put("message", Tr.f("这几步没成功：{0}。可以再点一次开关重试。", String.join(Tr.t("、"), bad)));
            if (on) r.put("phantom", run("device_config get activity_manager max_phantom_processes"));
        } catch (Exception ignored) { /* JSONObject 拼装异常忽略 */ }
        Log.i(Priv.TAG, "保活增强 " + (on ? "开" : "关") + "：" + r);
        return r;
    }

    /** 开着 VPN 时活动网络是 VPN 本身：看底下有没有一条连上了的 Wi-Fi（定时任务「仅 Wi-Fi」用） */
    static boolean vpnOverWifi(Context c) {
        android.net.ConnectivityManager cm = c.getSystemService(android.net.ConnectivityManager.class);
        for (android.net.Network n : cm.getAllNetworks()) {
            android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc != null && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) && !nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                && nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) return true;
        }
        return false;
    }
}
