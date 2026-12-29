package ha.chi.neo.ui.net;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.BlockCodec;
import ha.chi.neo.ui.model.NativeSessionPage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.util.function.Supplier;

/**
 * P4 正式版原生聊天本机网关 HTTP 客户端：拉取 /api/native/session/:id 分页块与 /api/file 本地图片字节。
 * 遇 /__proof 失效或 401/403 自动经 DevBridgeClient 本地重证凭据并重试一次（严禁重放写请求）。
 */
public final class NativeChatClient {
    private static final String TAG = "hachineo-native-net";
    private static final int DEFAULT_IMAGE_CAP = 12 * 1024 * 1024;

    public record PageResult(boolean ok, NativeSessionPage page, int statusCode, String error) {}

    public record BytesResult(boolean ok, byte[] data, int statusCode, String error) {}

    record ImageAttempt(BytesResult result, DevBridgeClient.ReadFailureKind failureKind) {}

    private NativeChatClient() {}

    public static PageResult fetchSessionPage(Context ctx, String sessionId, String beforeCursor, int blockBudget) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new PageResult(false, null, 400, NativeHostBridge.t("会话 ID 为空"));
        }
        int clamped = Math.max(20, Math.min(400, blockBudget));
        StringBuilder path = new StringBuilder("/api/native/session/");
        path.append(Uri.encode(sessionId)).append("?limit=").append(clamped);
        if (beforeCursor != null && !beforeCursor.isEmpty()) {
            path.append("&before=").append(Uri.encode(beforeCursor));
        }

        return fetchPagePath(ctx, path.toString());
    }

    /** 按书签 uuid + 字节偏移直达对应原生会话页（旧版 P1 网关若忽略 anchor 会返回最新页，调用方自动降级回溯）。 */
    public static PageResult fetchSessionPageAnchored(
        Context ctx,
        String sessionId,
        String anchorUuid,
        long anchorOff,
        int blockBudget
    ) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new PageResult(false, null, 400, NativeHostBridge.t("会话 ID 为空"));
        }
        int clamped = Math.max(20, Math.min(400, blockBudget));
        StringBuilder path = new StringBuilder("/api/native/session/");
        path.append(Uri.encode(sessionId)).append("?limit=").append(clamped);
        if (anchorUuid != null && !anchorUuid.isEmpty()) {
            path.append("&anchor=").append(Uri.encode(anchorUuid));
            if (anchorOff >= 0L) path.append("&off=").append(anchorOff);
        }
        return fetchPagePath(ctx, path.toString());
    }

    /** #18：按 nextCursor 向最新方向续读一页（?after=）。 */
    public static PageResult fetchSessionPageAfter(
        Context ctx,
        String sessionId,
        String afterCursor,
        int blockBudget
    ) {
        if (sessionId == null || sessionId.isEmpty() || afterCursor == null || afterCursor.isEmpty()) {
            return new PageResult(false, null, 400, NativeHostBridge.t("后向游标为空"));
        }
        int clamped = Math.max(20, Math.min(400, blockBudget));
        String path = "/api/native/session/" + Uri.encode(sessionId)
            + "?after=" + Uri.encode(afterCursor)
            + "&limit=" + clamped;
        return fetchPagePath(ctx, path);
    }

    private static PageResult fetchPagePath(Context ctx, String path) {
        DevBridgeClient.FetchResult res = DevBridgeClient.getJsonWithAutoRefresh(ctx, path);
        if (!res.ok()) {
            return new PageResult(false, null, res.statusCode(), res.error());
        }
        try {
            NativeSessionPage page = BlockCodec.decodeSessionPage(res.body());
            return new PageResult(true, page, 200, null);
        } catch (Exception e) {
            Log.w(TAG, "解析 /api/native/session 失败", e);
            return new PageResult(false, null, res.statusCode(), NativeHostBridge.f("解析原生会话页失败：{0}", e.getMessage()));
        }
    }

    /** 通过 /api/file?path= 拉取本地图片二进制（遇 401/403 或断连自动重刷桥接凭据一次，超时/中断/超限绝不重试）。 */
    public static BytesResult fetchLocalImage(Context ctx, String filePath, int maxBytes) {
        if (filePath == null || filePath.isEmpty()) {
            return new BytesResult(false, null, 400, NativeHostBridge.t("路径为空"));
        }
        String path = "/api/file?path=" + Uri.encode(filePath);
        int cap = maxBytes > 0 ? maxBytes : DEFAULT_IMAGE_CAP;
        if (!NativeHostBridge.hasProvedGatewayCredentials()) {
            String err = DevBridgeClient.refreshAndProve(ctx);
            if (err != null) return new BytesResult(false, null, 0, err);
        }
        return fetchLocalImageWith(() -> doGetBytes(path, cap), () -> DevBridgeClient.refreshAndProve(ctx));
    }

    static BytesResult fetchLocalImageWith(Supplier<ImageAttempt> attemptFn, Supplier<String> refreshFn) {
        ImageAttempt first = attemptFn.get();
        if (first.result().ok()) return first.result();
        if (!DevBridgeClient.shouldAutoRetryRead("GET", first.failureKind(), false)) {
            return first.result();
        }
        String refreshErr = refreshFn.get();
        if (refreshErr != null) {
            return new BytesResult(false, null, first.result().statusCode(), refreshErr);
        }
        return attemptFn.get().result();
    }

    private static ImageAttempt doGetBytes(String path, int maxBytes) {
        HttpURLConnection conn = null;
        try {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException(NativeHostBridge.t("读取已取消"));
            }
            conn = NativeHostBridge.openGateway("GET", path, null);
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(12000);
            int code = conn.getResponseCode();
            if (code != 200) {
                return new ImageAttempt(
                    new BytesResult(false, null, code, "HTTP " + code),
                    DevBridgeClient.classifyReadStatus(code, false)
                );
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int total = 0;
            try (InputStream in = conn.getInputStream()) {
                while (true) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException(NativeHostBridge.t("读取已取消"));
                    }
                    int n = in.read(buf);
                    if (n == -1) break;
                    if (n == 0) continue;
                    if (n > maxBytes - total) {
                        return new ImageAttempt(
                            new BytesResult(false, null, 413, NativeHostBridge.t("图片体积超过上限")),
                            DevBridgeClient.ReadFailureKind.RESPONSE_TOO_LARGE
                        );
                    }
                    total += n;
                    out.write(buf, 0, n);
                }
            }
            return new ImageAttempt(
                new BytesResult(true, out.toByteArray(), 200, null),
                DevBridgeClient.ReadFailureKind.NONE
            );
        } catch (IOException e) {
            DevBridgeClient.ReadFailureKind kind = DevBridgeClient.classifyReadException(
                e, Thread.currentThread().isInterrupted()
            );
            String msg = e.getMessage();
            if (msg == null || msg.isEmpty()) {
                msg = kind == DevBridgeClient.ReadFailureKind.READ_TIMEOUT ? NativeHostBridge.t("读取超时")
                    : (kind == DevBridgeClient.ReadFailureKind.INTERRUPTED ? NativeHostBridge.t("读取已取消") : NativeHostBridge.t("读取失败"));
            }
            return new ImageAttempt(new BytesResult(false, null, 0, msg), kind);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
