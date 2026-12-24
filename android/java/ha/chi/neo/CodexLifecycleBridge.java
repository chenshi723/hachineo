package ha.chi.neo;

import android.content.ComponentCallbacks2;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.util.Log;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.shell.CodexShellGuard;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Codnexture（Codex 引擎）Android 宿主生命周期桥接：
 *   1. 将 MainActivity / GatewayService 的 onTrimMemory(level) 异步防抖转发至 POST /api/codex/trim-memory（C1-18 / C5-06）；
 *   2. 在 GatewayService 注册 ConnectivityManager.NetworkCallback，网络切换/断连/恢复时异步防抖触发
 *      POST /api/codex/network-reset 清理上游连接池与隧道（C2-08）；
 *   3. 全部经 Env.gateway("POST", path, payload) 验真网关并携带 X-CC-Sig + X-CC-Body + 同源 Origin，网关未就绪时静默忽略。
 */
final class CodexLifecycleBridge {
    private static final String TAG = "codex-lifecycle";
    static final long TRIM_COOLDOWN_MS = 2_000L;
    static final long NETWORK_COOLDOWN_MS = 1_500L;

    private static final Object LOCK = new Object();
    private static long lastTrimMonoMs;
    private static int lastTrimLevel;
    private static long lastNetResetMonoMs;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "codex-lifecycle-bridge");
        t.setDaemon(true);
        return t;
    });

    private CodexLifecycleBridge() {}

    /** 仅对有实际内存压力意义的 TRIM_MEMORY_* 级别触发网关分片驱逐（忽略 RUNNING_MODERATE=5 及以下）。 */
    static boolean shouldTriggerTrim(int level) {
        return level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW;
    }

    /** 将 Android ComponentCallbacks2.TRIM_MEMORY_* 整型常量映射为稳定语义字符串。 */
    static String mapTrimMemoryLevel(int level) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) return "complete";
        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) return "moderate";
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) return "background";
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return "ui_hidden";
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) return "critical";
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return "running_low";
        return "none";
    }

    /** 构造 POST /api/codex/trim-memory 请求体（同时携带语义名与原始 androidLevel）。 */
    static String buildTrimMemoryBody(int level) {
        return "{\"level\":\"" + mapTrimMemoryLevel(level) + "\",\"androidLevel\":" + level + "}";
    }

    /** 构造 POST /api/codex/network-reset 请求体。 */
    static String buildNetworkResetBody(String reason) {
        return "{\"reason\":\"" + sanitizeReason(reason) + "\"}";
    }

    static String sanitizeReason(String raw) {
        if (raw == null) return "network_change";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 80));
        for (int i = 0; i < raw.length() && sb.length() < 80; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.' || c == ':') {
                sb.append(c);
            }
        }
        return sb.length() == 0 ? "network_change" : sb.toString();
    }

    /** 冷却防抖纯判定（单调毫秒）。 */
    static boolean shouldDispatch(long lastMonoMs, long nowMonoMs, long cooldownMs) {
        return lastMonoMs <= 0L || nowMonoMs < lastMonoMs || (nowMonoMs - lastMonoMs) >= cooldownMs;
    }

    /** 紧急内存压力（RUNNING_CRITICAL / COMPLETE）允许绕过较低级别的冷却窗口立即上报。 */
    static boolean shouldDispatchTrim(long lastMonoMs, int prevLevel, long nowMonoMs, int nextLevel, long cooldownMs) {
        if (!shouldTriggerTrim(nextLevel)) return false;
        if (shouldDispatch(lastMonoMs, nowMonoMs, cooldownMs)) return true;
        boolean urgent = nextLevel == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            || nextLevel >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE;
        return urgent && nextLevel != prevLevel;
    }

    static void notifyTrimMemory(Context ctx, int level) {
        if (!EngineMeta.currentIsCodex() || !shouldTriggerTrim(level)) return;
        long now = monotonicMs();
        synchronized (LOCK) {
            if (!shouldDispatchTrim(lastTrimMonoMs, lastTrimLevel, now, level, TRIM_COOLDOWN_MS)) return;
            lastTrimMonoMs = now;
            lastTrimLevel = level;
        }
        final byte[] payload = buildTrimMemoryBody(level).getBytes(StandardCharsets.UTF_8);
        submitPost(() -> sendJsonPost(Env.gateway("POST", "/api/codex/trim-memory", payload), payload, true));
    }

    static void notifyNetworkReset(Context ctx, String reason) {
        if (!EngineMeta.currentIsCodex()) return;
        long now = monotonicMs();
        synchronized (LOCK) {
            if (!shouldDispatch(lastNetResetMonoMs, now, NETWORK_COOLDOWN_MS)) return;
            lastNetResetMonoMs = now;
        }
        final byte[] payload = buildNetworkResetBody(reason).getBytes(StandardCharsets.UTF_8);
        submitPost(() -> sendJsonPost(Env.gateway("POST", "/api/codex/network-reset", payload), payload, false));
    }

    /**
     * 在 GatewayService 注册默认网络切换监听（仅 Codex 变体生效）：
     * 跳过注册时首次初始网络回调，在后续网络切换 / 断网 / 恢复时触发 network-reset；
     * 权限缺失或系统异常时降级返回 null，不阻断服务启动。
     */
    static AutoCloseable registerNetworkWatch(Context ctx) {
        if (ctx == null || !EngineMeta.currentIsCodex()) return null;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final ConnectivityManager cm;
        try {
            cm = appCtx.getSystemService(ConnectivityManager.class);
        } catch (RuntimeException e) {
            Log.w(TAG, "获取 ConnectivityManager 失败：" + e.getMessage());
            return null;
        }
        if (cm == null) return null;

        final AtomicBoolean seenInitial = new AtomicBoolean(false);
        final AtomicReference<Network> lastNet = new AtomicReference<>(null);
        final ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                if (seenInitial.compareAndSet(false, true)) {
                    lastNet.set(network);
                    return;
                }
                Network prev = lastNet.getAndSet(network);
                if (prev == null || !prev.equals(network)) {
                    notifyNetworkReset(appCtx, "network_change");
                }
            }

            @Override
            public void onLost(Network network) {
                seenInitial.set(true);
                lastNet.compareAndSet(network, null);
                notifyNetworkReset(appCtx, "network_change");
            }
        };

        try {
            cm.registerDefaultNetworkCallback(cb);
        } catch (RuntimeException e) {
            /* 含 SecurityException（缺少网络状态权限或系统限制） */
            Log.w(TAG, "注册网络切换监听被拒：" + e.getMessage());
            return null;
        }

        final AtomicBoolean closed = new AtomicBoolean(false);
        return () -> {
            if (closed.compareAndSet(false, true)) {
                try {
                    cm.unregisterNetworkCallback(cb);
                } catch (RuntimeException ignored) {
                    /* 服务销毁时注销网络回调失败忽略 */
                }
            }
        };
    }

    @FunctionalInterface
    private interface IoTask {
        void run() throws Throwable;
    }

    private static void submitPost(IoTask task) {
        try {
            EXEC.execute(() -> {
                try {
                    task.run();
                } catch (Throwable ignored) {
                    /* 网关尚未就绪或已离线时静默失败，避免影响系统回调 */
                }
            });
        } catch (RuntimeException ignored) {
            /* 线程池异常时不阻断宿主生命周期回调 */
        }
    }

    private static void sendJsonPost(HttpURLConnection conn, byte[] payload, boolean syncEpoch) {
        try {
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(2500);
            conn.setRequestProperty("Origin", "http://" + Env.host() + ":" + Env.port());
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int code = conn.getResponseCode();
            if (syncEpoch && code >= 200 && code < 300) {
                syncEngineEpochFromJson(readBoundedBody(conn.getInputStream()));
            }
        } catch (Throwable ignored) {
            /* 网关尚未就绪或已离线时静默失败，避免影响系统回调 */
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean syncEngineEpochFromJson(String body) {
        if (!EngineMeta.currentIsCodex()) return false;
        long ep = parseEngineEpochFromJson(body);
        if (ep <= 0L) return false;
        CodexShellGuard.onStreamState("", ep);
        return true;
    }

    static boolean syncEngineEpochFromJsonForEngine(boolean isCodex, String body) {
        if (!isCodex) return false;
        long ep = parseEngineEpochFromJson(body);
        if (ep <= 0L) return false;
        CodexShellGuard.onStreamStateForEngine(true, "", ep);
        return true;
    }

    private static long parseEngineEpochFromJson(String body) {
        if (body == null || body.trim().isEmpty()) return 0L;
        try {
            Map<String, Object> m = MiniJson.asObj(MiniJson.parse(body));
            return Math.max(0L, MiniJson.numLong(m, "engineEpoch", 0L));
        } catch (RuntimeException ignored) {
            /* 响应体非 JSON 或缺少 engineEpoch 时忽略 */
            return 0L;
        }
    }

    private static String readBoundedBody(InputStream in) {
        if (in == null) return "";
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            byte[] buf = new byte[512];
            int total = 0;
            int n;
            while (total < 4096 && (n = stream.read(buf, 0, Math.min(buf.length, 4096 - total))) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            /* 响应体读取失败时按空处理，不阻断后台内存裁剪 */
            return "";
        }
    }

    private static long monotonicMs() {
        return System.nanoTime() / 1_000_000L;
    }
}
