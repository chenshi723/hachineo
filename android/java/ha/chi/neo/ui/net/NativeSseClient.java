package ha.chi.neo.ui.net;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.NativeStreamEvent;
import ha.chi.neo.ui.model.StreamEventCodec;

import java.io.IOException;
import java.net.HttpURLConnection;

/**
 * 原生增量 SSE 客户端（订阅 /api/native/events）：
 * - 携带 Last-Event-ID 走 bus.mjs 完整续传链；
 * - 遇 401/403 或连接中断自动经 DevBridgeClient 刷新凭据并指数退避重连；
 * - 零 Android View 依赖，纯后台单线程可控关闭。
 */
public final class NativeSseClient {
    private static final String TAG = "hachineo-native-sse";

    public interface Listener {
        void onConnected(boolean resumed);
        default void onConnected(boolean resumed, boolean sentSinceCursor) { onConnected(resumed); }
        void onDisconnected(String reason);
        void onEvent(NativeStreamEvent event);
    }

    private final Context appCtx;
    private volatile String focusSessionId;
    private final Listener listener;
    private final Object connLock = new Object();
    private volatile boolean stopped;
    private HttpURLConnection activeConn;
    private volatile String initialSince;
    private volatile String skipRunId;
    private volatile String lastEventId = "";
    private volatile boolean lastAttemptSentSince;
    private Thread worker;

    public NativeSseClient(Context ctx, String focusSessionId, Listener listener) {
        this(ctx, focusSessionId, "", "", listener);
    }

    public NativeSseClient(Context ctx, String focusSessionId, String initialSince, String skipRunId, Listener listener) {
        this.appCtx = ctx == null ? null : ctx.getApplicationContext();
        this.focusSessionId = focusSessionId == null ? "" : focusSessionId;
        this.initialSince = initialSince == null ? "" : initialSince;
        this.skipRunId = skipRunId == null ? "" : skipRunId;
        this.listener = listener;
    }

    public void updateFocusSessionId(String nextFocusSessionId) {
        this.focusSessionId = nextFocusSessionId == null ? "" : nextFocusSessionId;
    }

    public void start() {
        synchronized (connLock) {
            if (worker != null || stopped) return;
            worker = new Thread(this::runLoop, "native-sse-" + shortId(focusSessionId));
            worker.setDaemon(true);
            worker.start();
        }
    }

    public void close() {
        HttpURLConnection conn;
        Thread t;
        synchronized (connLock) {
            stopped = true;
            conn = activeConn;
            activeConn = null;
            t = worker;
        }
        if (t != null) t.interrupt();
        if (conn != null) {
            // 不在调用者/主线程同步阻塞于 HttpURLConnection.disconnect()（B3-09）
            Thread closer = new Thread(() -> disconnectQuietly(conn), "native-sse-close");
            closer.setDaemon(true);
            closer.start();
        }
    }

    private void runLoop() {
        long backoffMs = 500L;
        while (!stopped) {
            if (!NativeHostBridge.hasProvedGatewayCredentials()) {
                String err = DevBridgeClient.refreshAndProve(appCtx);
                if (err != null) {
                    notifyDisconnected(err);
                    sleepQuietly(backoffMs);
                    backoffMs = Math.min(4000L, backoffMs * 2);
                    continue;
                }
            }
            HttpURLConnection conn = null;
            try {
                String sinceToken = effectiveSinceToken();
                String skipToken = effectiveSkipRunId();
                lastAttemptSentSince = !sinceToken.isEmpty();
                StringBuilder path = new StringBuilder("/api/native/events");
                String sep = "?";
                if (!focusSessionId.isEmpty()) {
                    path.append(sep).append("focus=").append(Uri.encode(focusSessionId));
                    sep = "&";
                }
                if (!sinceToken.isEmpty()) {
                    path.append(sep).append("since=").append(Uri.encode(sinceToken));
                    sep = "&";
                }
                if (!skipToken.isEmpty()) {
                    path.append(sep).append("skipRunId=").append(Uri.encode(skipToken));
                }
                conn = NativeHostBridge.openGateway("GET", path.toString(), null);
                synchronized (connLock) {
                    if (stopped) {
                        disconnectQuietly(conn);
                        conn = null;
                        return;
                    }
                    activeConn = conn;
                }
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(35000); // 网关每 10s 发一次 hb
                conn.setRequestProperty("Accept", "text/event-stream");
                if (!sinceToken.isEmpty()) {
                    conn.setRequestProperty("Last-Event-ID", sinceToken);
                }

                int code = conn.getResponseCode();
                if (stopped) return;
                if (code == 401 || code == 403) {
                    notifyDisconnected(NativeHostBridge.t("凭据失效，正在刷新…"));
                    DevBridgeClient.refreshAndProve(appCtx);
                    sleepQuietly(backoffMs);
                    backoffMs = Math.min(4000L, backoffMs * 2);
                    continue;
                }
                if (code != 200) {
                    notifyDisconnected(NativeHostBridge.f("事件流返回 HTTP {0}", code));
                    sleepQuietly(backoffMs);
                    backoffMs = Math.min(4000L, backoffMs * 2);
                    continue;
                }

                long openedAt = System.currentTimeMillis();
                boolean[] gotHealthyFrame = { false };
                readStream(conn, gotHealthyFrame);
                if (gotHealthyFrame[0] && System.currentTimeMillis() - openedAt >= 5000L) {
                    backoffMs = 500L;
                }
                if (!stopped) {
                    notifyDisconnected(NativeHostBridge.t("事件流已断开，重连中…"));
                    // HTTP 200 立即 EOF 时同样执行退避，防止空转死循环（B3-08）
                    sleepQuietly(backoffMs);
                    backoffMs = Math.min(4000L, backoffMs * 2);
                }
            } catch (IOException e) {
                if (!stopped) {
                    Log.i(TAG, "SSE 断线重连: " + e.getMessage());
                    notifyDisconnected(e.getMessage() == null ? NativeHostBridge.t("连接中断") : e.getMessage());
                    DevBridgeClient.refreshAndProve(appCtx);
                    sleepQuietly(backoffMs);
                    backoffMs = Math.min(4000L, backoffMs * 2);
                }
            } finally {
                synchronized (connLock) {
                    if (activeConn == conn) activeConn = null;
                }
                disconnectQuietly(conn);
            }
        }
    }

    private void readStream(HttpURLConnection conn, boolean[] gotHealthyFrame) throws IOException {
        try (java.io.InputStream in = conn.getInputStream()) {
            NativeSseFrameReader.read(
                in,
                NativeSseFrameReader.DEFAULT_MAX_FRAME_CHARS,
                () -> stopped,
                (id, json) -> dispatchFrame(id, json, gotHealthyFrame)
            );
        }
    }

    String effectiveSinceToken() {
        return !lastEventId.isEmpty() ? lastEventId : initialSince;
    }

    String effectiveSkipRunId() {
        return lastEventId.isEmpty() ? skipRunId : "";
    }

    String lastEventId() {
        return lastEventId;
    }

    String initialSince() {
        return initialSince;
    }

    String skipRunId() {
        return skipRunId;
    }

    void markAttemptSentSinceForTest(boolean sent) {
        lastAttemptSentSince = sent;
    }

    boolean dispatchFrame(String id, String json, boolean[] gotHealthyFrame) {
        if (stopped) return false;
        final NativeStreamEvent ev;
        try {
            ev = StreamEventCodec.decodeStreamEvent(json);
        } catch (Exception e) {
            // 解码失败不推进游标，清游标中止本条流触发快照重同步（B3-07）
            warnQuietly("SSE 帧解码失败，重置游标并重连: " + e.getMessage());
            lastEventId = "";
            initialSince = "";
            skipRunId = "";
            return false;
        }
        try {
            if (stopped) return false;
            if (ev instanceof NativeStreamEvent.Hello h) {
                if (listener != null) listener.onConnected(h.resume(), lastAttemptSentSince);
                // 非续传 hello 或已带替代游标时才清初始续传参数，防止无 ID hello 后断线丢失 initialSince（B3-07）
                if (!h.resume() || (id != null && !id.isEmpty())) {
                    initialSince = "";
                    skipRunId = "";
                }
            }
            if (stopped) return false;
            if (listener != null) listener.onEvent(ev);
        } catch (Exception e) {
            warnQuietly("SSE 帧投递异常，重置游标并重连: " + e.getMessage());
            lastEventId = "";
            initialSince = "";
            skipRunId = "";
            return false;
        }
        if (stopped) return false;
        if (id != null && !id.isEmpty()) {
            lastEventId = id;
            initialSince = "";
            skipRunId = "";
        }
        if (gotHealthyFrame != null && gotHealthyFrame.length > 0) gotHealthyFrame[0] = true;
        return true;
    }

    private static void warnQuietly(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (RuntimeException | LinkageError ignored) {
            /* JVM 单测桩无 android.util.Log 实现 */
        }
    }

    private static void disconnectQuietly(HttpURLConnection conn) {
        if (conn == null) return;
        try { conn.disconnect(); } catch (Exception ignored) { /* 关闭连接清理 */ }
    }

    private void notifyDisconnected(String reason) {
        if (listener != null && !stopped) listener.onDisconnected(reason);
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static String shortId(String s) {
        return s.length() > 8 ? s.substring(0, 8) : (s.isEmpty() ? "all" : s);
    }
}
