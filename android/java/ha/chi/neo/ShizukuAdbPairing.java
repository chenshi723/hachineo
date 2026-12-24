package ha.chi.neo;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * ShizukuSetup 的无线调试 ADB 传输、NSD 服务发现、APK 钉证书下载校验、配对执行与服务拉起助手。
 * 从 ShizukuSetup.java 拆出以控制根包单文件体积，所有安全校验、配对端口防冒充与线程退出行为保持 100% 等价。
 */
final class ShizukuAdbPairing {
    interface OnFound { void found(NsdServiceInfo s); }
    @FunctionalInterface interface ThrowingAction { void run() throws Exception; }

    static final class Disc implements NsdManager.DiscoveryListener {
        final ShizukuSetup shz;
        final List<NsdServiceInfo> sink;
        final OnFound cb;
        volatile OnFound lost;
        private volatile boolean active = true;

        Disc(ShizukuSetup shz, List<NsdServiceInfo> sink, OnFound cb) {
            this.shz = shz;
            this.sink = sink;
            this.cb = cb;
        }

        void cancel() { active = false; }
        boolean isActive() { return active; }

        @Override public void onStartDiscoveryFailed(String t, int e) { active = false; if (shz != null) shz.log("NSD 启动失败 " + t + " " + e); }
        @Override public void onStopDiscoveryFailed(String t, int e) { active = false; }
        @Override public void onDiscoveryStarted(String t) {}
        @Override public void onDiscoveryStopped(String t) { active = false; }
        @Override public void onServiceFound(NsdServiceInfo s) {
            if (!active) return;
            if (shz != null) shz.log("NSD 发现 " + s.getServiceType() + " " + s.getServiceName());
            if (sink != null) sink.add(s);
            if (cb != null) new Thread(() -> { if (active) cb.found(s); }, "nsd-resolve").start();
        }
        @Override public void onServiceLost(NsdServiceInfo s) {
            if (!active) return;
            OnFound onLost = lost;
            if (onLost != null) onLost.found(s);
        }
    }

    private ShizukuAdbPairing() {}

    /**
     * 老版本（0.6.1 及以前）激活时 adb 服务开在 127.0.0.1:5037、用完也不停：同机任何应用连上去，就能借我们配对过的
     * 钥匙拿到 shell。新版只开私有 socket（见 adb()），这里把老版本留下的那个收掉，整个过程只做一次。
     */
    static void sweepLegacyAdb(Context ctx, ShizukuSetup shz) {
        if (shz.prefs().getInt("adbSwept", 0) >= 1) return;
        int n = 0;
        File[] ps = new File("/proc").listFiles();
        for (File p : ps == null ? new File[0] : ps) {
            if (!p.getName().matches("\\d+")) continue;
            try {
                byte[] b = Files.readAllBytes(new File(p, "cmdline").toPath());
                String c = new String(b, StandardCharsets.UTF_8).replace('\0', ' ');
                if (!c.contains("fork-server") || c.contains("localfilesystem:")) continue;
                // 经加载器执行时（targetSdk 36 版）argv0 是 /system/bin/linker64，adb 在第二个
                String[] av = c.split(" ", 3);
                boolean isAdb = false;
                for (int i = 0; i < Math.min(2, av.length); i++) if (av[i].equals("adb") || av[i].endsWith("/adb")) isAdb = true;
                if (!isAdb) continue;
                android.os.Process.killProcess(Integer.parseInt(p.getName()));
                n++;
            } catch (Exception ignored) { /* 无权限或进程已退出的 /proc 条目跳过 */ }
        }
        boolean wifiOff = false;
        // 应用刚起来时 Shizuku 的 binder 可能还没到：等一会儿（最多 30 秒）再判断
        for (int i = 0; i < 30 && !Priv.running(); i++) { try { Thread.sleep(1000); } catch (InterruptedException e) { break; } }
        try {
            if (Build.VERSION.SDK_INT >= 30 && shz.prefs().getBoolean("paired", false) && shz.hasWss() && Priv.running() && !Priv.sui() && wirelessOn(ctx) != 0) {
                Settings.Global.putInt(ctx.getContentResolver(), "adb_wifi_enabled", 0);
                wifiOff = true;
            }
        } catch (Exception e) { shz.log("关无线调试失败：" + e.getMessage()); }
        shz.log("清理老版本留下的 adb 服务 " + n + " 个" + (wifiOff ? "，已关掉无线调试" : ""));
        shz.prefs().edit().putInt("adbSwept", 1).apply();
    }

    /** 下载官方 Shizuku APK 并强制校验包名与 CN=Rikka 签名证书 sha256（ShizukuSetup.PIN）。 */
    static File downloadAndVerifyApk(Context ctx, Env env, ShizukuSetup shz) throws Exception {
        shz.setPhase("downloading", Tr.t("获取 Shizuku 最新版…"));
        JSONObject rel = new JSONObject(new String(Installer.httpGetSmall("https://api.github.com/repos/RikkaApps/Shizuku/releases/latest"), StandardCharsets.UTF_8));
        JSONArray as = rel.getJSONArray("assets");
        JSONObject a = null;
        for (int i = 0; i < as.length(); i++) if (as.getJSONObject(i).optString("name").endsWith(".apk")) { a = as.getJSONObject(i); break; }
        if (a == null) throw new Exception(Tr.f("Shizuku {0} 里没有 APK", rel.optString("tag_name")));
        File f = new File(env.files, "updates/shizuku-" + System.currentTimeMillis() + ".apk");
        shz.done = 0; shz.total = a.optLong("size");
        shz.setPhase("downloading", Tr.f("下载 Shizuku {0}…", rel.optString("tag_name")));
        new Installer(env, new Installer.Progress() {
            @Override public void step(String m) { if (m.startsWith("  ")) shz.message = m.trim(); }
            @Override public void bytes(long d, long t) { shz.done = d; shz.total = t; }
        }).download(a.getString("browser_download_url"), f, a.optLong("size"), null);
        PackageInfo p = Apk.archiveInfo(ctx, f);
        if (p == null || !Priv.MANAGER.equals(p.packageName)) { f.delete(); throw new Exception(Tr.t("下载的不是 Shizuku 安装包")); }
        if (!ShizukuSetup.PIN.equals(Apk.signer(p))) { f.delete(); throw new Exception(Tr.t("Shizuku 安装包的签名不是官方的，拒绝安装")); }
        return f;
    }

    /** 找一个认我们钥匙的无线调试端口，连上并返回 serial；没有返回 null。只有认证被拒（钥匙真不认了）时 untrusted[0]=true */
    static String trustedSerial(ShizukuSetup shz, boolean[] untrusted) throws Exception {
        List<Integer> ports = shz.discover("_adb-tls-connect._tcp", 8000, Integer.MAX_VALUE);
        // mDNS 找不到（实测开着 VPN 时就找不到）：扫本机回环口，认出回 STLS 的那个端口
        if (ports.isEmpty()) { shz.log("mDNS 没找到，改扫本机端口"); ports = shz.probeLocalAdb(60); }
        // 荣耀 Magic V6 实测：无线调试开开关关之后 adbd 重启，mDNS 记录还挂着旧端口，adbd 也要
        // 几秒才重新监听。连不上 ≠ 钥匙失效：先探测真实端口重试，再等两秒重试，别误判成要重新配对。
        for (int attempt = 0; attempt < 3; attempt++) {
            shz.log("连接端口候选 " + ports);
            for (int port : ports) {
                String serial = "127.0.0.1:" + port;
                String out = shz.adb(20, "connect", serial);
                if (!out.contains("connected to")) {
                    if (out.contains("failed to authenticate")) untrusted[0] = true;   // 只有认证失败才是钥匙失效
                    continue;
                }
                String st = shz.adb(10, "-s", serial, "get-state").trim();
                if (st.equals("device")) return serial;
                shz.adb(10, "disconnect", serial); shz.log(serial + " 状态 " + st);
                return null;
            }
            if (attempt < 2) {
                List<Integer> p2 = shz.probeLocalAdb(60);
                if (!p2.isEmpty()) ports = p2;
                else Thread.sleep(2000);
            }
        }
        return null;
    }

    /** 执行配对码验证、adb pair 与连接验证（拒绝自动采用 mDNS 端口以防第三方应用劫持配对码）。 */
    static void runPairSequence(ShizukuSetup shz, String code, int given) throws Exception {
        shz.setPhase("pairing", Tr.t("配对中…"));
        shz.pairNote(Tr.t("配对中…"), false);
        // 端口只认用户照配对框填的：只有一个配对服务也可能是冒充的，自动发码等于把码交出去
        if (given <= 0) {
            shz.setPhase("pairing", Tr.f("为防别的应用冒充配对服务，码要和端口一起填：端口是配对框里「IP 地址和端口」冒号后面那串数字，如 {0}", code + " 37285"));
            shz.pairNote(Tr.f("码和端口一起填，如 {0}（端口在配对框里）", code + " 37285"), true);
            return;
        }
        shz.setPairPort(given);
        String out = shz.adb(30, "pair", "127.0.0.1:" + given, code);
        if (!out.contains("Successfully paired")) {
            shz.setPhase("pairing", Tr.f("配对没成功（{0}）。码可能过期了：重新点「使用配对码配对设备」，填新码", out.trim()));
            shz.pairNote(Tr.t("配对没成功，填新的配对码"), true);
            return;
        }
        // 「配对成功」是对方说的：冒充的配对服务也能这么回（审查 v0.5.3 H1 残余）。
        // 连上无线调试、确认钥匙真被信任了才记 paired、才报成功
        shz.stopPairDiscovery();
        if (Priv.running()) {     // 只是补配对（Shizuku 本来就在跑）：不用重启它
            String s = trustedSerial(shz, new boolean[1]);
            if (s == null) { shz.failNote(Tr.t("配对回了成功，但本机的无线调试不认我们的钥匙，配对可能被别的应用截了。到「无线调试」里取消多出来的配对设备，再重新配对")); return; }
            shz.adb(10, "disconnect", s);
            shz.markPaired();
            shz.markPairVerified();
            shz.cancelNote();
            shz.setPhase("done", Tr.t("✓ 已重新配对。重启手机后会自动激活（需连着 Wi‑Fi）"));
            return;
        }
        shz.pairNote(Tr.t("✓ 配对成功，正在启动 Shizuku…"), false);
        Thread.sleep(1500);
        if (!shz.connectAndStart(true)) {
            shz.failNote(Tr.t("配对回了成功，但连不上无线调试：确认「无线调试」开关开着再点「激活」；还不行就到「无线调试」里取消多出来的配对设备，重新配对"));
            return;
        }
        shz.markPairVerified();
    }

    /** 拉起 libshizuku.so、按需执行前后台往返补投，并等待 Shizuku binder 到达。 */
    static void startServerAndWait(Context ctx, ShizukuSetup shz, String serial, boolean bounce) throws Exception {
        shz.setPhase("starting", Tr.t("启动 Shizuku 服务…"));
        String out = shz.adb(40, "-s", serial, "shell", shz.starter());
        if (bounce) {
            try {
                // 整段在设备侧执行：切到桌面（荣耀上 shell 解析不了 HOME intent 就注入 Home 键），
                // 3 秒后经 shell 的 am start 把应用叫回前台。用 shell 叫回不受安卓后台起 Activity 的限制。
                String cmp = ctx.getPackageName() + "/" + MainActivity.class.getName();
                String r = shz.adb(20, "-s", serial, "shell",
                    "am start -c android.intent.category.HOME 2>/dev/null || input keyevent 3; sleep 3; am start --activity-reorder-to-front -n " + cmp);
                shz.adb(10, "disconnect", serial);
                shz.log("自动切出切回：" + ShizukuSetup.tail(r));
            } catch (Exception e) {
                shz.log("自动切出切回失败：" + e.getMessage());
                try { shz.adb(10, "disconnect", serial); } catch (Exception ignored) { /* 断连失败忽略 */ }
                ShizukuSetupNotice.bounceBack(ctx, shz);   // adb 都不行了：留条通知，点一下回来同样触发补投
            }
        } else {
            shz.adb(10, "disconnect", serial);
        }
        // 第一阶段：等 60 秒（每 30 秒确认服务进程还在），没到就转入第二阶段（最多再等 10 分钟）。
        boolean[] alive = new boolean[1];
        for (int i = 0; i < 240 && !Priv.running(); i++) {
            Thread.sleep(250);
            if (i > 0 && i % 120 == 0) {
                shz.setPhase("starting", Tr.f("正在连接 Shizuku 服务（{0} 秒）…", i / 4));
                alive[0] = nudgeAndCheck(ctx, shz, serial, alive[0], out);
            }
        }
        if (!Priv.running() && !alive[0]) throw new Exception(Tr.t("Shizuku 没起来：") + ShizukuSetup.tail(out));
        // 第二阶段：服务进程在、凭据还没到。系统只在应用状态变化时补投——让用户切出去再切回来。
        for (int i = 0; i < 2400 && !Priv.running(); i++) {
            if (i == 0) shz.setPhase("starting", EngineMeta.currentIsCodex()
                ? Tr.t("Shizuku 已启动，切回桌面再返回 Codnexture 即可完成连接")
                : Tr.t("Shizuku 已启动，切回桌面再返回 HachiNeo 即可完成连接"));
            Thread.sleep(250);
            if (i > 0 && i % 120 == 0) alive[0] = nudgeAndCheck(ctx, shz, serial, alive[0], out);
        }
        if (!Priv.running()) throw new Exception(Tr.t("等待 Shizuku 连接超时（10 分钟）：") + (alive[0] ? Tr.t("（服务进程仍在，请点「刷新」或重新激活）") : Tr.t("服务进程已退出")));
    }

    /** 看一眼服务进程还在不在（不在就直接抛「没起来」），顺便再敲一次门。返回进程是否还在 */
    private static boolean nudgeAndCheck(Context ctx, ShizukuSetup shz, String serial, boolean wasAlive, String out) throws Exception {
        try {
            String c = shz.adb(15, "connect", serial);
            if (c.contains("connected to")) {
                String pid = shz.adb(15, "-s", serial, "shell", "pidof shizuku_server").trim();
                shz.adb(10, "disconnect", serial);
                if (pid.isEmpty()) throw new Exception(Tr.t("Shizuku 没起来：") + ShizukuSetup.tail(out));
                try { ctx.startService(new Intent(ctx, ShzNudge.class)); } catch (Throwable ignored) { /* 补投尽力而为 */ }
                return true;
            }
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().startsWith(Tr.t("Shizuku 没起来："))) throw e;
            shz.log("检查服务进程失败，继续等：" + e.getMessage());
        }
        return wasAlive;
    }

    /** 静默验证无线调试配对：1=有效，0=明确失效（unauthorized/failed to authenticate），-1=暂无法验证不改记录 */
    static int verifyPairOverAdb(ShizukuSetup shz) throws Exception {
        List<Integer> ports = shz.discover("_adb-tls-connect._tcp", 6000, Integer.MAX_VALUE);
        if (ports.isEmpty()) ports = shz.probeLocalAdb(60);
        // 只有 adb 明说认证不过（failed to authenticate / unauthorized）才算配对失效；连不上、超时、端口刚好在重开，
        // 都只是这次验证不了，换下一个端口试，试完也不改记录 —— 不然无线调试临时断一下就把自动激活关了（#131）
        for (int port : ports) {
            String serial = "127.0.0.1:" + port;
            String out = shz.adb(15, "connect", serial);
            String state = out.contains("connected to") ? shz.adb(10, "-s", serial, "get-state").trim() : "";
            shz.adb(10, "disconnect", serial);
            if (state.equals("device")) return 1;
            if (out.contains("failed to authenticate") || state.contains("unauthorized")) return 0;
        }
        if (!ports.isEmpty()) shz.log("这次没能验证配对（连不上无线调试），配对记录不改");
        return -1;
    }

    static boolean onWifi(Context ctx) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        NetworkCapabilities nc = cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
        // 走蜂窝上网但 Wi‑Fi 也连着（"WLAN 助理"之类）：看所有网络
        for (android.net.Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
        }
        return false;
    }

    static int wirelessOn(Context ctx) { return Settings.Global.getInt(ctx.getContentResolver(), "adb_wifi_enabled", 0); }

    /**
     * adb 服务只开在应用私有目录里的 Unix socket 上（目录 0700，别的应用连不进来），用完就停。
     * 注意 ADB_SERVER_SOCKET 环境变量不认 localfilesystem:（实测会退回 5037），只能用 -L
     */
    static String adbSock(Env env) { return "localfilesystem:" + new File(env.files, ".adb-shz.sock").getPath(); }

    static void adbQuit(Env env, ShizukuSetup shz) {
        File s = new File(env.files, ".adb-shz.sock");
        if (!s.exists()) return;
        try { shz.adb(5, "kill-server"); } catch (Exception ignored) { /* 停 adb 服务失败忽略 */ }
        s.delete();
    }

    /** 跑工具包里的 adb，返回合并后的输出；超时就杀掉 */
    static String adb(Env env, ShizukuSetup shz, int timeoutSec, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(env.bin("adb").getPath());
        cmd.add("-L"); cmd.add(adbSock(env));
        Collections.addAll(cmd, args);
        ProcessBuilder pb = env.proc(cmd.toArray(new String[0]));
        pb.environment().remove("CCAPP_TOKEN_FILE");
        pb.directory(env.home);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().close();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        Thread rd = new Thread(() -> {
            try (InputStream in = p.getInputStream()) { byte[] b = new byte[4096]; for (int n; (n = in.read(b)) > 0; ) synchronized (bo) { bo.write(b, 0, n); } }
            catch (Exception ignored) { /* 读取异常由进程输出体现 */ }
        });
        rd.start();
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) p.destroyForcibly();
        rd.join(2000);
        String out;
        synchronized (bo) { out = bo.toString("UTF-8"); }
        shz.log("adb " + String.join(" ", args).replaceAll("\\b\\d{6}$", "******") + " → " + ShizukuSetup.tail(out));
        return out;
    }

    /** 在 try/finally 中成对执行 NSD 发现启停：等待窗口中断或抛异常时仍保证停止监听。 */
    static void runDiscoveryWindow(ThrowingAction startFn, ThrowingAction waitFn, Runnable stopFn) throws Exception {
        startFn.run();
        try {
            waitFn.run();
        } finally {
            try { stopFn.run(); } catch (Exception ignored) { /* 忽略停止发现异常，避免覆盖主异常 */ }
        }
    }

    /** 找本机广播的 mDNS 服务端口。局域网里别的设备也可能在广播：优先地址是本机的那些 */
    static List<Integer> discover(Context ctx, ShizukuSetup shz, String type, long ms, int maxResolutions) throws Exception {
        NsdManager nm = ctx.getSystemService(NsdManager.class);
        if (nm == null) return Collections.emptyList();
        List<NsdServiceInfo> found = Collections.synchronizedList(new ArrayList<>());
        Disc l = new Disc(shz, found, null);
        runDiscoveryWindow(
            () -> nm.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l),
            () -> {
                long t0 = SystemClock.elapsedRealtime(), first = -1;
                while (SystemClock.elapsedRealtime() - t0 < ms) {
                    long now = SystemClock.elapsedRealtime();
                    if (first < 0 && !found.isEmpty()) first = now;
                    if (first >= 0 && now - first > 1000) break;
                    Thread.sleep(100);
                }
            },
            () -> {
                l.cancel();
                nm.stopServiceDiscovery(l);
            }
        );
        Set<String> mine = ShizukuProbe.localAddrs();
        List<Integer> local = new ArrayList<>(), other = new ArrayList<>();
        List<NsdServiceInfo> candidates;
        synchronized (found) { candidates = new ArrayList<>(found.subList(0, Math.min(found.size(), maxResolutions))); }
        for (NsdServiceInfo s : candidates) {
            NsdServiceInfo r = ShizukuProbe.resolve(nm, s, shz::log);
            if (r == null || r.getPort() <= 0) continue;
            InetAddress h = r.getHost();
            shz.log("发现 " + s.getServiceName() + " → " + (h == null ? "?" : h.getHostAddress()) + ":" + r.getPort());
            (h != null && mine.contains(h.getHostAddress()) ? local : other).add(r.getPort());
        }
        local.addAll(other);
        return local;
    }
}
