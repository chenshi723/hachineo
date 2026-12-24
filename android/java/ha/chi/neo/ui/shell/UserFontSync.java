package ha.chi.neo.ui.shell;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.theme.ThemePrefs;
import ha.chi.neo.ui.theme.UserFontStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 从网关 /api/fonts/file/<id> 拉取并持久缓存用户导入字体到 filesDir/user-fonts/。 */
final class UserFontSync {
    private static final long MAX_FONT_BYTES = 32L * 1024L * 1024L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-user-fonts");
        t.setDaemon(true);
        return t;
    });
    private static final Map<String, List<Runnable>> IN_FLIGHT = new HashMap<>();

    private UserFontSync() {}

    static void ensureActiveCached(Context ctx, Runnable onReady) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        ThemePrefs p = ThemePrefs.read(app);
        String uiId = UserFontStore.userFontId(p.uifont);
        String readId = UserFontStore.userFontId(p.readfont);
        if (!uiId.isEmpty() && !UserFontStore.isCached(app, uiId)) downloadAsync(app, uiId, onReady, 0);
        if (!readId.isEmpty() && !readId.equals(uiId) && !UserFontStore.isCached(app, readId)) {
            downloadAsync(app, readId, onReady, 0);
        }
    }

    private static void downloadAsync(Context app, String id, Runnable onReady, int attempt) {
        synchronized (IN_FLIGHT) {
            List<Runnable> waiters = IN_FLIGHT.get(id);
            if (waiters != null) { if (onReady != null) waiters.add(onReady); return; }
            List<Runnable> created = new ArrayList<>(2);
            if (onReady != null) created.add(onReady);
            IN_FLIGHT.put(id, created);
        }
        IO.execute(() -> {
            boolean ok = false;
            try {
                File target = UserFontStore.cacheFile(app, id);
                if (target != null) {
                    File dir = target.getParentFile();
                    if (dir != null && !dir.exists()) dir.mkdirs();
                    File tmp = new File(dir, id + ".tmp");
                    try {
                        ok = downloadToFile(id, tmp) && tmp.length() >= 12 && tmp.length() <= MAX_FONT_BYTES;
                        if (ok) UserFontStore.replaceFileAtomically(tmp, target);
                    } finally {
                        if (!ok && tmp.exists() && !tmp.delete()) { /* 忽略清理临时字体文件失败 */ }
                    }
                }
            } catch (Exception ignored) { /* 网络或读写异常，保留内置字体回落 */ }
            List<Runnable> callbacks;
            synchronized (IN_FLIGHT) { callbacks = IN_FLIGHT.remove(id); }
            if (ok) {
                UserFontStore.invalidate(id);
                if (callbacks != null && !callbacks.isEmpty()) MAIN.post(() -> callbacks.forEach(Runnable::run));
            } else if (attempt == 0 && !UserFontStore.isCached(app, id)) {
                Runnable retryCb = (callbacks == null || callbacks.isEmpty()) ? null : () -> callbacks.forEach(Runnable::run);
                MAIN.postDelayed(() -> downloadAsync(app, id, retryCb, 1), 1500L);
            }
        });
    }

    private static boolean downloadToFile(String id, File tmp) throws Exception {
        if (!NativeHostBridge.hasProvedGatewayCredentials() && !NativeHostBridge.proveGateway(true)) return false;
        String path = "/api/fonts/file/" + id;
        HttpURLConnection conn = openFontConn(path);
        try {
            int code = conn.getResponseCode();
            if (code == 401 || code == 403) {
                conn.disconnect();
                if (!NativeHostBridge.proveGateway(true)) return false;
                conn = openFontConn(path);
                code = conn.getResponseCode();
            }
            if (code != 200 || conn.getContentLengthLong() > MAX_FONT_BYTES) return false;
            try (InputStream body = conn.getInputStream()) {
                return body != null && writeStreamMaybeUnpackWoff(body, tmp);
            }
        } finally { conn.disconnect(); }
    }

    private static HttpURLConnection openFontConn(String path) throws Exception {
        HttpURLConnection conn = NativeHostBridge.openGateway("GET", path, null);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15_000);
        conn.setUseCaches(false);
        conn.setRequestProperty("Accept-Encoding", "identity");
        return conn;
    }

    private static boolean writeStreamMaybeUnpackWoff(InputStream in, File tmp) throws Exception {
        byte[] head = new byte[4];
        for (int got = 0; got < 4; ) {
            int n = in.read(head, got, 4 - got);
            if (n < 0) return false;
            got += n;
        }
        if (UserFontStore.isWoffHeader(head, 4)) {
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            raw.write(head, 0, 4);
            if (!copyBounded(in, raw, MAX_FONT_BYTES - 4L)) return false;
            byte[] sfnt = UserFontStore.unpackWoffIfNeeded(raw.toByteArray());
            if (sfnt == null || sfnt.length < 12 || sfnt.length > MAX_FONT_BYTES) return false;
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(sfnt); }
            return true;
        }
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(head, 0, 4);
            return copyBounded(in, out, MAX_FONT_BYTES - 4L);
        }
    }

    private static boolean copyBounded(InputStream in, OutputStream out, long maxBytes) throws Exception {
        byte[] buf = new byte[16384];
        long total = 0L;
        for (int n; (n = in.read(buf)) != -1; ) {
            total += n;
            if (total > maxBytes) return false;
            out.write(buf, 0, n);
        }
        return true;
    }
}
