package ha.chi.neo;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 可选无线 ADB 保活与 Wi-Fi 切换自动重连引擎（对齐上游 v0.7.19 + v0.7.20 热修）：
 *   - 单独授权（Consent.SHZ_TCP），关闭时立即撤销并清理本应用开启的 tcpip 5555 / USB 调试；
 *   - 后台有界探测（NSD 最多解析 3 个、端口探测上限 8 秒、候选最多 3 个）；
 *   - 后台轻量拉起（最多等 10 秒凭据，不持 busy 跑 11 分钟循环）；
 *   - 监听 Wi-Fi 网络切换/断开事件触发快速复核与自动恢复，配合指数退避（30s→300s）。
 */
final class ShizukuKeepalive {
    static final int TCP_PORT = 5555;
    static final String TCP_SERIAL = "127.0.0.1:" + TCP_PORT;
    static final int PREPARE_NSD_MS = 4_000;
    static final int PREPARE_NSD_MAX = 3;
    static final int PREPARE_PROBE_SEC = 8;
    static final int PREPARE_CANDIDATE_MAX = 3;

    private final Context ctx;
    private final ShizukuSetup shz;

    private volatile ScheduledExecutorService worker;
    private volatile ConnectivityManager.NetworkCallback wifiCallback;
    private ScheduledFuture<?> wifiDebounce;
    private volatile boolean watching;
    private volatile String state = "waiting";
    private volatile long nextPrepareAt;
    private volatile long nextCheckAt;
    private volatile int failStreak;
    private volatile boolean teardownPending;
    private final AtomicBoolean teardownRunning = new AtomicBoolean();

    ShizukuKeepalive(Context ctx, ShizukuSetup shz) {
        this.ctx = ctx;
        this.shz = shz;
    }

    /** 纯 JVM 可测：失败退避步长（30s, 60s, 120s, 240s, 封顶 300s）。 */
    static long backoffDelayMs(int streak) {
        int s = Math.max(1, Math.min(streak, 5));
        return Math.min(300_000L, 30_000L << Math.min(s - 1, 4));
    }

    /** 纯 JVM 可测：识别 ADB 传输未授权与普通暂不可用。 */
    static String classifyTransportFailure(String combined) {
        if (combined != null && combined.matches("(?is).*(unauthorized|failed to authenticate).*")) {
            return "unauthorized";
        }
        return "unavailable";
    }

    /** 纯 JVM 可测：保活运行前提校验。 */
    static boolean isAllowedState(int sdk, boolean sui, boolean enabled, boolean installed, boolean hasWss, boolean paired) {
        return sdk >= 30 && !sui && enabled && installed && hasWss && paired;
    }

    boolean enabled() { return Consent.on(ctx, Consent.SHZ_TCP); }
    String state() { return state; }
    boolean shouldTeardownAfterIdle() { return teardownPending && !enabled(); }

    void setEnabled(boolean on, String pageVisit) {
        failStreak = 0;
        nextPrepareAt = 0;
        nextCheckAt = 0;
        if (on) {
            teardownPending = false;
            Consent.grant(ctx, Consent.SHZ_TCP, "1", pageVisit);
            state = "waiting";
            synchronized (this) {
                if (watching) ensureActiveWatchLocked();
            }
            scheduleImmediateCheck();
        } else {
            teardownPending = true;
            Consent.revoke(ctx, Consent.SHZ_TCP);
            state = "waiting";
            synchronized (this) {
                pauseActiveWatchLocked();
            }
            // 回退本应用开启的 tcpip 5555 与 USB 调试开关，避免关闭后端口仍长期暴露
            startTeardownAsync();
        }
    }

    void startTeardownAsync() {
        if (!teardownRunning.compareAndSet(false, true)) return;
        Thread t = new Thread(this::teardown, "shz-adb-keepalive-off");
        t.setDaemon(true);
        t.start();
    }

    private boolean hasOwnedAdbState() {
        return shz.prefs().getBoolean("adbKeepaliveSetTcp", false)
            || shz.prefs().getBoolean("adbKeepaliveEnabledUsb", false);
    }

    private void teardown() {
        boolean busyAcquired = false;
        try {
            // 先拿到 shz.busy 再读持久化归属标记，彻底杜绝 prepare() 写标记前读到陈旧 false 漏清理的竞态。
            for (int i = 0; i < 20; i++) {
                if (enabled()) { teardownPending = false; return; }
                if (shz.tryAcquireBusyForKeepalive(false)) { busyAcquired = true; break; }
                try { Thread.sleep(250); } catch (InterruptedException e) { return; }
                if (i == 19) return; // teardownPending 仍为 true，当前占锁任务调 idle() 时会立即接力完成回退
            }
            if (enabled()) { teardownPending = false; return; }
            boolean ownedTcp = shz.prefs().getBoolean("adbKeepaliveSetTcp", false);
            boolean ownedUsb = shz.prefs().getBoolean("adbKeepaliveEnabledUsb", false);
            if (!ownedTcp && !ownedUsb) { teardownPending = false; return; }
            if (ownedTcp) {
                shz.prefs().edit().remove("adbKeepaliveSetTcp").commit();
                try {
                    if (!enabled() && safeSystemTcpPort() == TCP_PORT) {
                        shz.adb(8, "connect", TCP_SERIAL);
                        if (!enabled()) shz.adb(8, "-s", TCP_SERIAL, "usb");
                        try { shz.adb(5, "disconnect", TCP_SERIAL); } catch (Exception ignored) { /* 断连清理异常可忽略 */ }
                    }
                } catch (Exception e) {
                    shz.log("关闭无线 ADB 保活切回 USB 失败：" + e.getMessage());
                }
            }
            if (ownedUsb) {
                shz.prefs().edit().remove("adbKeepaliveEnabledUsb").commit();
                try {
                    // 写 ADB_ENABLED=0 前再次复核仍处于关闭态，防重开瞬间误关调试。
                    if (!enabled() && shz.hasWss()) Settings.Global.putInt(ctx.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
                } catch (Exception e) {
                    shz.log("关闭无线 ADB 保活恢复 USB 调试失败：" + e.getMessage());
                }
            }
            teardownPending = false;
        } finally {
            teardownRunning.set(false);
            if (busyAcquired) shz.finishKeepaliveWork();
        }
    }

    synchronized void startWatch() {
        watching = true;
        if (enabled()) {
            ensureActiveWatchLocked();
        } else if (hasOwnedAdbState()) {
            // 进程被杀或取消持久验证后重启：保活开关为 OFF 但盘上仍记录我们开过 5555/ADB，立即补回退。
            teardownPending = true;
            startTeardownAsync();
        }
    }

    private void ensureActiveWatchLocked() {
        if (worker != null) return;
        ScheduledExecutorService w = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "shz-adb-keepalive");
            t.setDaemon(true);
            return t;
        });
        state = "waiting";
        worker = w;
        // 首轮延迟 15 秒，给紧随其后的 reactivateAsync(false) 留出激活窗口，避免 0ms 抢占 busy 把自动激活顶掉
        w.scheduleWithFixedDelay(() -> tick(w), 15, 15, TimeUnit.SECONDS);
        registerWifiCallback(w);
    }

    private void pauseActiveWatchLocked() {
        if (wifiDebounce != null) { wifiDebounce.cancel(false); wifiDebounce = null; }
        unregisterWifiCallback();
        if (worker != null) worker.shutdown();
        worker = null;
    }

    synchronized void stopWatch() {
        watching = false;
        pauseActiveWatchLocked();
    }

    private void registerWifiCallback(ScheduledExecutorService w) {
        if (Build.VERSION.SDK_INT < 30) return;
        try {
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { triggerAfterWifiChange(w); }
                @Override public void onLost(Network network) { triggerAfterWifiChange(w); }
            };
            cm.registerNetworkCallback(req, cb);
            wifiCallback = cb;
        } catch (RuntimeException e) {
            shz.log("注册 Wi-Fi 监听失败（将沿用定时巡检）：" + e.getMessage());
        }
    }

    private void unregisterWifiCallback() {
        ConnectivityManager.NetworkCallback cb = wifiCallback;
        wifiCallback = null;
        if (cb == null) return;
        try {
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            if (cm != null) cm.unregisterNetworkCallback(cb);
        } catch (RuntimeException ignored) {
            // 回调未注册或系统服务已释放时忽略
        }
    }

    private synchronized void triggerAfterWifiChange(ScheduledExecutorService w) {
        if (!allowed(w)) return;
        nextCheckAt = 0;
        if (wifiDebounce != null) wifiDebounce.cancel(false);
        try { wifiDebounce = w.schedule(() -> tick(w), 1500, TimeUnit.MILLISECONDS); }
        catch (RuntimeException ignored) { /* 执行器已关闭 */ }
    }

    private void scheduleImmediateCheck() {
        ScheduledExecutorService w = worker;
        if (w == null) return;
        try { w.schedule(() -> tick(w), 1000, TimeUnit.MILLISECONDS); }
        catch (RuntimeException ignored) { /* 执行器已关闭 */ }
    }

    private boolean allowed(ScheduledExecutorService w) {
        return worker == w && isAllowedState(Build.VERSION.SDK_INT, Priv.sui(), enabled(),
            Priv.installed(), shz.hasWss(), shz.prefs().getBoolean("paired", false));
    }

    private void backoffPrepare() {
        int streak = Math.min(failStreak + 1, 5);
        failStreak = streak;
        long delay = backoffDelayMs(streak);
        long until = SystemClock.elapsedRealtime() + delay;
        nextPrepareAt = until;
        nextCheckAt = until;
    }

    private void tick(ScheduledExecutorService w) {
        if (!allowed(w)) return;
        long now = SystemClock.elapsedRealtime();
        boolean running = Priv.running();
        // 就绪态按 60 秒低频复核；未授权/传输失败退避窗口内同样避免每 15 秒空转 fork adb/getprop。
        if (now < nextCheckAt) return;
        if (!shz.tryAcquireBusyForKeepalive(true)) return;
        boolean triedWireless = false;
        try {
            running = Priv.running();
            boolean listening = systemTcpListening();
            if (!running || !Priv.granted() || !"ready".equals(state) || !listening) {
                state = "waiting";
                if (!listening) {
                    int configuredPort = systemTcpPort();
                    if (configuredPort > 0) {
                        state = configuredPort == TCP_PORT ? "unavailable" : "conflict";
                        return;
                    }
                    if (!running || !Priv.verified() || !shz.onWifi()) return;
                    if (SystemClock.elapsedRealtime() < nextPrepareAt) {
                        state = "unavailable";
                        return;
                    }
                    state = "preparing";
                    triedWireless = true;
                    if (!prepare(w)) {
                        backoffPrepare();
                        return;
                    }
                }
                if (!allowed(w)) return;
                String result = shz.adb(8, "connect", TCP_SERIAL);
                String transport = shz.adb(5, "-s", TCP_SERIAL, "get-state").trim();
                if (!"device".equals(transport)) {
                    state = classifyTransportFailure(result + transport);
                    backoffPrepare();
                    return;
                }
                if (!Priv.running()) {
                    if (!allowed(w)) return;
                    // Binder 还没投递时，尤其是双包共存，先确认服务是否已运行。
                    String pid = shz.adb(5, "-s", TCP_SERIAL, "shell", "pidof shizuku_server").trim();
                    if (pid.matches("[0-9]+(\\s+[0-9]+)*")) {
                        try { ctx.startService(new Intent(ctx, ShzNudge.class)); } catch (RuntimeException ignored) { /* 补投触发尽力而为 */ }
                        state = "binder";
                        return;
                    }
                    if (!allowed(w) || teardownPending || Priv.running()) return;
                    startServerFromKeepalive(w);
                }
                if (allowed(w)) {
                    boolean readyNow = Priv.verified();
                    state = readyNow ? "ready" : "binder";
                    if (readyNow) {
                        failStreak = 0;
                        nextPrepareAt = 0;
                        nextCheckAt = SystemClock.elapsedRealtime() + 60_000L;
                    }
                }
            } else {
                nextCheckAt = SystemClock.elapsedRealtime() + 60_000L;
            }
        } catch (Exception e) {
            state = "unavailable";
            if (triedWireless) backoffPrepare();
            shz.log("无线 ADB 保活：" + e.getMessage());
            if ("starting".equals(shz.phase)) shz.setFromKeepalive("error", Tr.t("Shizuku 未能自动恢复，稍后再试"));
        } finally {
            if (triedWireless) shz.restoreWifi();
            shz.finishKeepaliveWork();
        }
    }

    /** 保活后台轻量拉起：只短等 10 秒观察凭据，绝不在后台持着 busy 跑 startServer 的 11 分钟循环 */
    private void startServerFromKeepalive(ScheduledExecutorService w) throws Exception {
        String out = shz.adb(25, "-s", TCP_SERIAL, "shell", shz.starter());
        try { shz.adb(5, "disconnect", TCP_SERIAL); } catch (Exception ignored) { /* 断连清理异常可忽略 */ }
        try { ctx.startService(new Intent(ctx, ShzNudge.class)); } catch (Throwable ignored) { /* 补投尽力而为 */ }
        for (int i = 0; i < 40 && !Priv.running(); i++) {
            if (!allowed(w) || teardownPending || shz.isActivateQueued()) return;
            Thread.sleep(250);
        }
        if (!Priv.running() && out != null && !out.trim().isEmpty()) {
            shz.log("无线 ADB 保活已拉起服务，等待系统投递凭据：" + ShizukuSetup.tail(out));
        }
    }

    private boolean prepare(ScheduledExecutorService w) throws Exception {
        shz.recordWifiOrig();
        if (!shz.openWireless()) { state = "unavailable"; return false; }
        if (!allowed(w)) return false;
        String serial = findTransport(w, shz.discover("_adb-tls-connect._tcp", PREPARE_NSD_MS, PREPARE_NSD_MAX));
        if (serial == null && allowed(w)) serial = findTransport(w, shz.probeLocalAdb(PREPARE_PROBE_SEC));
        if (serial == null || !allowed(w)) { state = "unavailable"; return false; }
        int configuredPort = systemTcpPort();
        if (configuredPort == TCP_PORT) return systemTcpListening();
        if (configuredPort > 0) { state = "conflict"; return false; }
        // 已确认 TLS 配对身份才切换设备端通道。切换时 adbd 会短暂重启。
        boolean usbWasEnabled = Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.ADB_ENABLED, 0) != 0;
        if (!usbWasEnabled && !Settings.Global.putInt(ctx.getContentResolver(), Settings.Global.ADB_ENABLED, 1)) return false;
        if (!usbWasEnabled) shz.prefs().edit().putBoolean("adbKeepaliveEnabledUsb", true).commit();
        boolean ready = false;
        boolean markedTcp = false;
        try {
            if (!allowed(w)) return false;
            // 先落盘归属标记再调 adb tcpip 5555：即使 5 秒超时后端口才就绪或进程中止，重启/关闭仍能识别并回退。
            shz.prefs().edit().putBoolean("adbKeepaliveSetTcp", true).commit();
            markedTcp = true;
            shz.adb(8, "-s", serial, "tcpip", String.valueOf(TCP_PORT));
            for (int i = 0; i < 20; i++) {
                if (systemTcpListening()) { ready = true; break; }
                Thread.sleep(250);
            }
            if (!ready) state = "unavailable";
            return ready;
        } finally {
            int portAfter = safeSystemTcpPort();
            if (markedTcp && !ready && portAfter <= 0) {
                shz.prefs().edit().remove("adbKeepaliveSetTcp").commit();
            }
            if (!usbWasEnabled && !ready && portAfter <= 0) {
                Settings.Global.putInt(ctx.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
                shz.prefs().edit().remove("adbKeepaliveEnabledUsb").commit();
            }
        }
    }

    private String findTransport(ScheduledExecutorService w, List<Integer> ports) throws Exception {
        int cap = Math.min(ports.size(), PREPARE_CANDIDATE_MAX);
        for (int port : ports.subList(0, cap)) {
            if (!allowed(w)) break;
            String candidate = "127.0.0.1:" + port;
            if (shz.adb(5, "connect", candidate).contains("connected to")
                    && "device".equals(shz.adb(3, "-s", candidate, "get-state").trim())) return candidate;
        }
        return null;
    }

    private boolean systemTcpListening() throws Exception {
        if (systemTcpPort() != TCP_PORT) return false;
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            socket.connect(new InetSocketAddress("127.0.0.1", TCP_PORT), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private int safeSystemTcpPort() {
        try { return systemTcpPort(); } catch (Exception ignored) { return -1; }
    }

    private int systemTcpPort() throws Exception {
        Process p = new ProcessBuilder("/system/bin/getprop", "service.adb.tcp.port").start();
        try (InputStream in = p.getInputStream(); InputStream err = p.getErrorStream(); OutputStream out = p.getOutputStream()) {
            if (!p.waitFor(1, TimeUnit.SECONDS) || p.exitValue() != 0) {
                throw new IOException("Unable to read the system ADB port");
            }
            byte[] value = new byte[32];
            int read = in.read(value);
            if (read <= 0) return 0;
            String property = new String(value, 0, read, StandardCharsets.UTF_8).trim();
            return property.isEmpty() ? 0 : Integer.parseInt(property);
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }
}
