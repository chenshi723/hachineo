package ha.chi.neo;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import java.io.File;
import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/**
 * Shizuku 一条龙：下载 → 安装 → 激活 → 授权 →（重启后）自动重新激活。
 *
 * 本类独占无线调试配对与 Shizuku 激活状态机：busy / handedOff / activateQueued / activateAfterInstall 的线程交接、
 * NsdManager _adb-tls-pairing._tcp 发现句柄寿命、5 分钟单调冷却、退出清理与权限恢复时机；
 * 底层 ADB 传输、配对与拉起流程委托 ShizukuAdbPairing，通知渲染委托无状态 ShizukuSetupNotice。
 */
final class ShizukuSetup {
    static final String TAG = "hachineo-shz";
    /** Shizuku 官方发布包的签名证书（CN=Rikka）sha256：GitHub 资产没有摘要，靠钉证书防掉包 */
    static final String PIN = "268b5590e868fb08bae7e0ac413564cd1ff88f5ccff74af9dbd0dc918e30db30";
    static final String CH = "shizuku";
    static final int NOTE = 30;
    static final String WSS = "android.permission.WRITE_SECURE_SETTINGS";
    static final long PAIR_CHECK_COOLDOWN_MS = 5 * 60_000L;

    private static ShizukuSetup inst;
    static synchronized ShizukuSetup get(Context c) { if (inst == null) inst = new ShizukuSetup(c.getApplicationContext()); return inst; }

    private final Context ctx;
    private final Env env;
    private final ShizukuKeepalive keepalive;
    volatile String phase = "idle", message = "";
    volatile long done, total;
    volatile boolean fullScreenDenied;

    private volatile boolean busy, activateAfterInstall, activateQueued, handedOff;
    private volatile File stagedShizukuApk;
    /** 配对是否仍被信任：1 有效、0 失效、-1 没验证过 */
    private volatile int pairOk = -1;
    private volatile long pairCheckedAt = -1;
    /** 激活前无线调试原本状态：0 关、1 开、-1 不知道 */
    private volatile int wifiOrig = -1;
    /** 这次配对期间的会话生命周期对象（代次 + 已发现配对服务表 + 主选端口），隔离迟到 NSD 回调污染。 */
    private final PairSession pairSession = new PairSession();
    private ShizukuAdbPairing.Disc pairDisc;
    /** 最近的诊断记录（设置页可展开看；有的 ROM 不让读 logcat） */
    private final ArrayDeque<String> ring = new ArrayDeque<>();

    /** 配对会话代次与发现状态容器：起/停监听均递增代次，拒绝过期回调写回 pairSeen/pairPort。 */
    static final class PairSession {
        private long gen;
        private boolean active;
        private int port = -1;
        private final Map<String, Integer> seen = new ConcurrentHashMap<>();

        synchronized long begin() {
            gen++;
            active = true;
            port = -1;
            seen.clear();
            return gen;
        }

        synchronized long invalidate() {
            gen++;
            active = false;
            seen.clear();
            return gen;
        }

        synchronized boolean isCurrent(long sessionGen) { return active && gen == sessionGen; }
        synchronized long generation() { return gen; }
        synchronized int port() { return port; }
        synchronized void setPort(int p) { port = p; }
        synchronized Map<String, Integer> snapshotSeen() { return new HashMap<>(seen); }

        synchronized boolean onResolved(long sessionGen, String serviceName, int resolvedPort, String hostAddr, Set<String> localAddrs) {
            if (!active || gen != sessionGen || resolvedPort <= 0) return false;
            if (serviceName != null) seen.put(serviceName, resolvedPort);
            boolean preferLocal = hostAddr == null || localAddrs == null || localAddrs.isEmpty() || localAddrs.contains(hostAddr) || port <= 0;
            if (!preferLocal) return false;
            boolean fresh = port != resolvedPort;
            port = resolvedPort;
            return fresh;
        }

        synchronized boolean onLost(long sessionGen, String serviceName) {
            if (!active || gen != sessionGen || serviceName == null) return false;
            return seen.remove(serviceName) != null;
        }
    }

    private ShizukuSetup(Context c) {
        ctx = c;
        env = new Env(c);
        keepalive = new ShizukuKeepalive(c, this);
        ensureNotificationChannel(c);
        ShizukuSetupNotice.flushStaleNote(c);
        new Thread(() -> ShizukuAdbPairing.sweepLegacyAdb(ctx, this), "shz-sweep").start();
    }

    static void ensureNotificationChannel(Context c) { ShizukuSetupNotice.ensureNotificationChannel(c); }

    /** 用户退出应用：收起配对 / 激活通知、分屏提醒并注销 NSD 配对监听，避免后台泄漏 */
    void onExit() { stopPairDiscovery(); cancelNote(); SplitPairingHost.clear(ctx); }

    SharedPreferences prefs() { return ctx.getSharedPreferences("shz", Context.MODE_PRIVATE); }
    boolean hasWss() { return ctx.checkSelfPermission(WSS) == PackageManager.PERMISSION_GRANTED; }

    void put(JSONObject o) throws Exception {
        JSONArray lg;
        synchronized (ring) { lg = new JSONArray(ring); }
        o.put("setup", new JSONObject().put("phase", phase).put("message", message).put("done", done).put("total", total).put("log", lg));
        o.put("autostart", autostart());
        o.put("adbKeepalive", adbKeepalive());
        o.put("adbKeepaliveState", keepalive.state());
        o.put("adbKeepaliveSupported", Build.VERSION.SDK_INT >= 30 && !Priv.sui());
        o.put("splitPairing", SplitPairingHost.status());
        o.put("paired", prefs().getBoolean("paired", false));
        o.put("pairOk", pairOk);
        o.put("pairedBefore", prefs().contains("pairedAt"));
        if (Priv.running()) verifyPairAsync();
        o.put("wss", hasWss());
        long bootAt = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        SharedPreferences sp = prefs();
        o.put("bootMissed", sp.getBoolean("paired", false) && autostart()
            && bootAt > sp.getLong("pairedAt", Long.MAX_VALUE) && sp.getLong("bootSeen", 0) < bootAt);
        o.put("bootAt", bootAt / 60000);
        o.put("wireless", Build.VERSION.SDK_INT >= 30);
    }

    private void set(String p, String m) {
        if ("pairing".equals(phase) && !"pairing".equals(p)) SplitPairingHost.clear(ctx);
        phase = p; message = m == null ? "" : m;
        log(p + " " + message);
    }
    void setPhase(String p, String m) { set(p, m); }
    void setFromKeepalive(String p, String m) { set(p, m); }

    void log(String m) {
        Log.i(TAG, m);
        synchronized (ring) {
            ring.addLast(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()) + " " + m);
            while (ring.size() > 40) ring.removeFirst();
        }
    }

    // ── 下载 + 安装 ──────────────────────────────────────────────────────
    void install(boolean thenActivate) {
        synchronized (this) { if (busy) return; busy = true; }
        startInstall(thenActivate);
    }

    /** 调用方已经占着 busy：下载安装线程接手，跑完由它放掉 */
    private void startInstall(boolean thenActivate) {
        activateAfterInstall = thenActivate;
        new Thread(() -> {
            try {
                File f = ShizukuAdbPairing.downloadAndVerifyApk(ctx, env, this);
                stagedShizukuApk = f;
                set("installing", EngineMeta.currentIsCodex()
                    ? Tr.t("在系统弹窗里点「安装」（第一次需要先允许 Codnexture 安装应用）")
                    : Tr.t("在系统弹窗里点「安装」（第一次需要先允许 HachiNeo 安装应用）"));
                Apk.install(ctx, f, "shizuku");
            } catch (Exception e) {
                set("error", Tr.t("装 Shizuku 失败：") + e.getMessage() + Tr.t("。也可以去 https://shizuku.rikka.app/download/ 手动下载"));
            } finally {
                // 下载期间又点了「激活」（排队了）：交给装好之后的 onInstalled 去激活，别留在队列里等下一次 idle
                // 才冒出来；这里也不能走 idle()：系统安装框还没点，马上激活会再下一份（DeepSeek 复核 b7 低-8）
                synchronized (ShizukuSetup.this) { busy = false; if (activateQueued) { activateQueued = false; activateAfterInstall = true; } }
            }
        }, "shz-install").start();
    }

    void onInstalled(boolean ok, String msg) {
        File staged = stagedShizukuApk;
        stagedShizukuApk = null;
        if (staged != null) staged.delete();
        new File(env.files, "updates/shizuku.apk").delete();
        if (!ok) { set("error", Tr.t("没装上：") + msg); return; }
        set("idle", Tr.t("✓ Shizuku 已安装"));
        if (activateAfterInstall) activate();
    }

    // ── 激活状态机 ───────────────────────────────────────────────────────
    /** 用户点的"激活"。正在忙（比如自动重新激活还在跑）就排队，等这一轮结束接着来，不悄悄吞掉 */
    void activate() {
        synchronized (this) {
            if (busy) { activateQueued = true; log("上一步还在进行，激活排队中"); return; }
            busy = true;
        }
        wifiOrig = -1;
        new Thread(() -> {
            try {
                wifiOrig = ShizukuAdbPairing.wirelessOn(ctx);
                doActivate();
            } catch (Exception e) { set("error", e.getMessage()); }
            finally {
                if (handedOff) handedOff = false;
                else {
                    // 没激活成：我们打开的无线调试关回去（11-04 报告 A6）。转去配对的除外，用户正要在里面点配对码
                    if (!Priv.running() && !"pairing".equals(phase)) restoreWifi();
                    idle();
                }
            }
        }, "shz-activate").start();
    }

    private void idle() {
        ShizukuAdbPairing.adbQuit(env, this);
        boolean again, teardown;
        synchronized (this) {
            busy = false;
            again = activateQueued && !Priv.granted();
            activateQueued = false;
            teardown = keepalive.shouldTeardownAfterIdle();
        }
        if (teardown) keepalive.startTeardownAsync();
        if (again) activate();
    }

    synchronized boolean tryAcquireBusyForKeepalive(boolean skipPairing) {
        if (busy || (skipPairing && "pairing".equals(phase))) return false;
        busy = true;
        return true;
    }
    boolean isActivateQueued() { return activateQueued; }
    void finishKeepaliveWork() { idle(); }
    void recordWifiOrig() { wifiOrig = ShizukuAdbPairing.wirelessOn(ctx); }

    private void doActivate() throws Exception {
        // 没装：busy 直接交给安装线程（审查 #107 09-014）。
        if (!Priv.installed()) { handedOff = true; startInstall(true); return; }
        if (Priv.running()) { requestPermission(); return; }
        if (Build.VERSION.SDK_INT < 30) {
            set("error", Tr.t("安卓 11 以下没有无线调试，需要用电脑执行一次：adb shell ") + starter()); return;
        }
        if (Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 0) {
            set("need_dev", Tr.t("先打开「开发者选项」：设置 → 关于手机 → 连点「版本号」7 次。开好后回来再点一次「激活」"));
            ShizukuSetupNotice.startActivity(ctx, new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
            return;
        }
        if (!onWifi()) { set("need_wifi", Tr.t("无线调试要连着 Wi‑Fi 才能用（不需要能上网）。连上 Wi‑Fi 后再点「激活」")); return; }
        if (connectAndStart(true)) return;
        startPairing();
    }

    boolean openWireless() throws Exception {
        if (ShizukuAdbPairing.wirelessOn(ctx) == 0 && hasWss()) {
            if (wifiOrig < 0) wifiOrig = 0;
            Settings.Global.putInt(ctx.getContentResolver(), "adb_wifi_enabled", 1);
            for (int i = 0; i < 20 && ShizukuAdbPairing.wirelessOn(ctx) == 0; i++) Thread.sleep(250);
            Thread.sleep(1500);
        }
        return ShizukuAdbPairing.wirelessOn(ctx) != 0;
    }

    /** 已配对过的情况：开无线调试（有 WRITE_SECURE_SETTINGS 时自己开）→ 连 → 起服务。成功返回 true */
    boolean connectAndStart(boolean bounce) throws Exception {
        if (ShizukuAdbPairing.wirelessOn(ctx) == 0 && hasWss()) set("connecting", Tr.t("打开无线调试…"));
        if (!openWireless()) { log("无线调试没开，也没有 WRITE_SECURE_SETTINGS 去开它"); return false; }
        set("connecting", Tr.t("寻找本机的无线调试端口…"));
        boolean[] untrusted = new boolean[1];
        String serial = ShizukuAdbPairing.trustedSerial(this, untrusted);
        if (serial != null) {
            markPaired();    // 钥匙被信任了（不管是哪次配对的）：重启后能自动来
            ShizukuAdbPairing.startServerAndWait(ctx, this, serial, bounce);
            restoreWifi();
            cancelNote();
            requestPermission();
            return true;
        }
        // 端口在、却连不上：本机已不再信任我们的 adb 钥匙（在无线调试里被"取消保存"了），得重新配对
        if (untrusted[0] && prefs().getBoolean("paired", false)) { prefs().edit().putBoolean("paired", false).apply(); log("钥匙不再被信任，需要重新配对"); }
        return false;
    }

    void markPaired() {
        if (!prefs().getBoolean("paired", false)) prefs().edit().putBoolean("paired", true).putLong("pairedAt", System.currentTimeMillis()).apply();
    }

    void markPairVerified() {
        pairOk = 1;
        pairCheckedAt = SystemClock.elapsedRealtime();
    }

    void setPairPort(int port) { pairSession.setPort(port); }

    private void startPairing() {
        startPairDiscovery();
        set("pairing", EngineMeta.currentIsCodex()
            ? Tr.t("第一次需要配对：在打开的设置里进「无线调试」→ 打开它 →「使用配对码配对设备」。屏幕顶部会一直悬着 Codnexture 的通知，点「填配对码」，把 6 位码和配对框里的端口一起填，如 123456 37285（也可以填在这里）")
            : Tr.t("第一次需要配对：在打开的设置里进「无线调试」→ 打开它 →「使用配对码配对设备」。屏幕顶部会一直悬着 HachiNeo 的通知，点「填配对码」，把 6 位码和配对框里的端口一起填，如 123456 37285（也可以填在这里）"));
        pairNote(Tr.t("在无线调试里点「使用配对码配对设备」，然后点下面的「填配对码」"), true);
        ShizukuSetupNotice.openWirelessDebugSettings(ctx);
    }

    void onCode(String input) { onCode(input, null); }

    /**
     * @param done 流程结束时调用（通知栏的广播靠它挂住）。最多挂 8 秒防前台广播 ANR。
     */
    void onCode(String input, Runnable done) {
        AtomicBoolean fired = new AtomicBoolean();
        Runnable fin = () -> { if (done != null && fired.compareAndSet(false, true)) done.run(); };
        if (done != null) new Handler(Looper.getMainLooper()).postDelayed(fin, 8_000);
        String c = "";
        int port = -1;
        for (String tok : (input == null ? "" : input).split("[^0-9]+")) {
            if (tok.length() == 6 && c.isEmpty()) c = tok;
            else if (tok.length() >= 4 && tok.length() <= 5) port = Integer.parseInt(tok);
        }
        if (c.isEmpty()) { pairNote(Tr.t("配对码是 6 位数字，再填一次"), true); set("pairing", Tr.t("配对码是 6 位数字")); fin.run(); return; }
        synchronized (this) {
            if (busy) { fin.run(); return; }
            busy = true;
        }
        final String code = c;
        final int given = port;
        new Thread(() -> {
            try { ShizukuAdbPairing.runPairSequence(this, code, given); }
            catch (Exception e) { failNote(Tr.t("配对出错：") + e.getMessage()); }
            finally { idle(); fin.run(); }   // 配对失败不关无线调试：码填错了用户还要接着在里面重配
        }, "shz-pair").start();
    }

    String starter() throws Exception {
        return ctx.getPackageManager().getApplicationInfo(Priv.MANAGER, 0).nativeLibraryDir + "/libshizuku.so";
    }

    private void requestPermission() {
        if (Priv.granted()) { onPermission(true); return; }
        set("permission", Tr.t("Shizuku 已启动：在弹窗里点「允许」"));
        try { Shizuku.requestPermission(Priv.REQ); } catch (Throwable t) { set("error", Tr.t("请求授权失败：") + t); }
    }

    /** Priv 的授权回调转过来 */
    void onPermission(boolean ok) {
        if (!ok) { set("error", Tr.t("Shizuku 授权被拒绝了。再点「授权」重试")); return; }
        if (!hasWss()) log("grant WSS → " + Priv.run("pm grant " + ctx.getPackageName() + " " + WSS));
        set("done", hasWss() ? Tr.t("✓ 已激活。重启手机后会自动重新激活（需连着 Wi‑Fi）") : Tr.t("✓ 已激活"));
        cancelNote();
    }

    /** 重启后、或 Shizuku 被杀后自动重新激活。开机时 Wi‑Fi 可能还没连上，最多等 3 分钟。 */
    void reactivateAsync(boolean boot) {
        if (!autostart() || !prefs().getBoolean("paired", false) || !hasWss()) return;
        if (Build.VERSION.SDK_INT < 30 || !Priv.installed() || Priv.sui()) return;   // Sui 随系统起，不用无线调试拉
        new Thread(() -> {
            try {
                if (boot) Thread.sleep(10_000);
                for (int i = 0; i < 18 && !onWifi(); i++) Thread.sleep(10_000);
                // 避免与 verifyPairAsync 的短时探测撞锁后直接放弃开机/起服务自动激活（最多等 30 秒）
                for (int w = 0; w < 60; w++) {
                    synchronized (ShizukuSetup.this) {
                        if (Priv.running()) return;
                        if (!busy) { busy = true; break; }
                    }
                    if (w == 59) return;
                    Thread.sleep(500);
                }
                wifiOrig = -1;
                try {
                    wifiOrig = ShizukuAdbPairing.wirelessOn(ctx);
                    if (!onWifi()) { failNote(Tr.t("没连 Wi‑Fi，Shizuku 没能自动激活。连上 Wi‑Fi 后点此重试")); return; }
                    if (!connectAndStart(false)) failNote(Tr.t("Shizuku 自动激活没成功，点此重试"));
                } finally { if (!Priv.running()) restoreWifi(); idle(); }
            } catch (Exception e) {
                failNote(Tr.t("Shizuku 自动激活失败：") + e.getMessage());
            }
        }, "shz-reactivate").start();
    }

    static boolean pairCheckCooldownActive(long checkedAt, long nowMono) {
        return checkedAt >= 0 && nowMono - checkedAt < PAIR_CHECK_COOLDOWN_MS;
    }

    /** 打开设置页时静默验证一次配对（最多 5 分钟一次），只在无线调试本来就开着时验证。 */
    void verifyPairAsync() {
        if (!prefs().getBoolean("paired", false) || Build.VERSION.SDK_INT < 30 || busy) return;
        long now = SystemClock.elapsedRealtime();
        if (pairCheckCooldownActive(pairCheckedAt, now) || ShizukuAdbPairing.wirelessOn(ctx) == 0) return;
        pairCheckedAt = now;
        new Thread(() -> {
            synchronized (this) { if (busy) return; busy = true; }
            try {
                int res = ShizukuAdbPairing.verifyPairOverAdb(this);
                if (res == 1) pairOk = 1;
                else if (res == 0) {
                    pairOk = 0;
                    prefs().edit().putBoolean("paired", false).apply();
                    log("配对已失效（无线调试里被取消保存了）");
                }
            } catch (Exception e) { log("验证配对出错：" + e.getMessage()); }
            finally { idle(); }
        }, "shz-verify").start();
    }

    /** 用户点"重新配对"：Shizuku 在跑也照样走配对 */
    boolean repair() {
        synchronized (this) { if (busy) return false; busy = true; }
        wifiOrig = -1;
        new Thread(() -> {
            try {
                wifiOrig = ShizukuAdbPairing.wirelessOn(ctx);
                if (Build.VERSION.SDK_INT < 30) { set("error", Tr.t("安卓 11 以下没有无线调试")); return; }
                if (!onWifi()) { set("need_wifi", Tr.t("无线调试要连着 Wi‑Fi 才能用。连上 Wi‑Fi 后再点「重新配对」")); return; }
                startPairing();
            } finally { idle(); }
        }, "shz-repair").start();
        return true;
    }

    boolean autostart() { return Consent.on(ctx, Consent.SHZ_AUTO); }
    void setAutostart(boolean on, String pageVisit) {
        if (on) Consent.grant(ctx, Consent.SHZ_AUTO, "1", pageVisit); else Consent.revoke(ctx, Consent.SHZ_AUTO);
        prefs().edit().remove("autostart").apply();
    }
    boolean adbKeepalive() { return keepalive.enabled(); }
    void setAdbKeepalive(boolean on, String pageVisit) { keepalive.setEnabled(on, pageVisit); }
    void startKeepaliveWatch() { keepalive.startWatch(); }
    void stopKeepaliveWatch() { keepalive.stopWatch(); }

    // ── 网络 / ADB / NSD 配对监听与通知转发 ──────────────────────────────
    boolean onWifi() { return ShizukuAdbPairing.onWifi(ctx); }

    void restoreWifi() {
        if (wifiOrig != 0 || !hasWss()) return;
        try { Settings.Global.putInt(ctx.getContentResolver(), "adb_wifi_enabled", 0); log("无线调试已关回去"); }
        catch (Exception e) { log("关无线调试失败：" + e.getMessage()); }
        wifiOrig = -1;
    }

    String adb(int timeoutSec, String... args) throws Exception { return ShizukuAdbPairing.adb(env, this, timeoutSec, args); }
    List<Integer> discover(String type, long ms, int maxResolutions) throws Exception { return ShizukuAdbPairing.discover(ctx, this, type, ms, maxResolutions); }
    List<Integer> probeLocalAdb(int timeoutSeconds) throws Exception { return ShizukuProbe.probeLocalAdb(timeoutSeconds); }

    /** 配对对话框开着的期间持续监听：配对服务只在对话框显示时存在，按会话代次隔离迟到回调 */
    private synchronized void startPairDiscovery() {
        stopPairDiscovery();
        NsdManager nm = ctx.getSystemService(NsdManager.class);
        if (nm == null) return;
        final long sessionGen = pairSession.begin();
        Set<String> mine = ShizukuProbe.localAddrs();
        ShizukuAdbPairing.Disc d = new ShizukuAdbPairing.Disc(this, null, s -> {
            if (!pairSession.isCurrent(sessionGen)) return;
            NsdServiceInfo r = ShizukuProbe.resolve(nm, s, this::log);
            if (r == null || r.getPort() <= 0 || !pairSession.isCurrent(sessionGen)) return;
            InetAddress h = r.getHost();
            String hostAddr = h == null ? null : h.getHostAddress();
            boolean fresh = pairSession.onResolved(sessionGen, s.getServiceName(), r.getPort(), hostAddr, mine);
            if (!pairSession.isCurrent(sessionGen)) return;
            if (fresh && "pairing".equals(phase)) pairNote(Tr.t("配对框出现了：点「填配对码」，填 6 位码和配对框里的端口"), true);
            log("配对服务 " + s.getServiceName() + " → " + (hostAddr == null ? "?" : hostAddr) + ":" + r.getPort());
        });
        d.lost = s -> pairSession.onLost(sessionGen, s.getServiceName());     // 配对框关了，服务就没了；重开会换新端口
        pairDisc = d;
        try {
            nm.discoverServices("_adb-tls-pairing._tcp", NsdManager.PROTOCOL_DNS_SD, pairDisc);
        } catch (RuntimeException e) {
            d.cancel();
            pairDisc = null;
            pairSession.invalidate();
            log("启动配对 NSD 监听失败：" + e.getMessage());
        }
    }

    synchronized void stopPairDiscovery() {
        pairSession.invalidate();
        if (pairDisc == null) return;
        ShizukuAdbPairing.Disc d = pairDisc;
        pairDisc = null;
        d.cancel();
        try {
            NsdManager nm = ctx.getSystemService(NsdManager.class);
            if (nm != null) nm.stopServiceDiscovery(d);
        } catch (Exception ignored) { /* 停止监听异常忽略 */ }
    }

    static boolean canUseFullScreen(int sdkInt, boolean nmAllowed) { return sdkInt < 34 || nmAllowed; }
    void pairNote(String text, boolean withInput) { ShizukuSetupNotice.showPairNote(ctx, this, text, withInput); }
    void failNote(String text) { set("error", text); ShizukuSetupNotice.showFailNote(ctx, text); }
    void cancelNote() { ShizukuSetupNotice.cancelNote(ctx); }

    static String tail(String s) {
        s = s == null ? "" : s.trim();
        return s.length() > 300 ? "…" + s.substring(s.length() - 300) : s;
    }
}
