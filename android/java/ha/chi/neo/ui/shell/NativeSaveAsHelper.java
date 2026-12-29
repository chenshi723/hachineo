package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Base64;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.PathTarget;
import ha.chi.neo.ui.net.DevBridgeClient;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.UiToast;
import ha.chi.neo.ui.theme.UiCopy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.BiConsumer;

/** Native SAF ACTION_CREATE_DOCUMENT Save-As helper (REQ_NATIVE_SAVE_AS = 1803). */
public final class NativeSaveAsHelper {
    public static final int REQ_NATIVE_SAVE_AS = 1803;
    private static final int COPY_BUF_BYTES = 32 * 1024;
    private static final String PREF_NAME = "hachineo_native_ui";
    private static final String KEY_SRC = "pending_native_save_src", KEY_NAME = "pending_native_save_name", KEY_MIME = "pending_native_save_mime";

    private record PendingSave(
        String sourcePath, byte[] rawBytes, String displayName, String mime, BiConsumer<Boolean, String> onResult
    ) {}

    @FunctionalInterface public interface SizeQuery { long size() throws Exception; }
    @FunctionalInterface public interface DeleteAction { boolean delete() throws Exception; }

    private static volatile Handler uiHandler;
    private static PendingSave pending;
    private static WeakReference<Activity> pendingOwner;

    private NativeSaveAsHelper() {}

    private static Handler ui() {
        Handler h = uiHandler;
        if (h == null) { h = new Handler(Looper.getMainLooper()); uiHandler = h; }
        return h;
    }

    public static void startSaveAs(Activity act, String pathOrDataUrl, String name, String mime) {
        startSaveAs(act, pathOrDataUrl, name, mime, null);
    }

    public static void startSaveAs(Activity act, String pathOrDataUrl, String name, String mime, BiConsumer<Boolean, String> onResult) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        String src = normalizeSourcePath(pathOrDataUrl);
        if (src.isEmpty()) { notifyResult(act, onResult, false, "missing", UiCopy.saveFailed("missing"), true); return; }
        String safeMime = resolveMime(src, mime);
        launchPicker(act, new PendingSave(src, null, resolveFileName(src, name, safeMime), safeMime, onResult), true);
    }

    public static void startSaveBytes(Activity act, byte[] data, String name, String mime, BiConsumer<Boolean, String> onResult) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        if (data == null) { notifyResult(act, onResult, false, "missing", UiCopy.saveFailed("missing"), true); return; }
        String safeMime = (mime != null && !mime.trim().isEmpty()) ? mime.trim() : "application/octet-stream";
        launchPicker(act, new PendingSave("", data.clone(), resolveFileName("data:", name, safeMime), safeMime, onResult), false);
    }

    public static boolean onActivityResult(Activity act, int req, int res, Intent data) {
        if (req != REQ_NATIVE_SAVE_AS) return false;
        PendingSave task = pending;
        pending = null; pendingOwner = null;
        if (task == null && act != null) task = consumePersisted(act);
        else if (act != null) writePersisted(act, null, null, null);
        if (act == null || res != Activity.RESULT_OK || data == null || data.getData() == null || task == null) {
            if (act != null && res == Activity.RESULT_OK && data != null && data.getData() != null && task == null) {
                deleteIfEmptyAsync(act, data.getData());
                UiToast.showLong(act, NativeTheme.t("导出状态已丢失，请重新保存"));
            } else if (task != null && task.onResult() != null) {
                task.onResult().accept(false, "cancel");
            }
            return true;
        }
        final Uri dstUri = data.getData();
        final Context appCtx = act.getApplicationContext();
        final WeakReference<Activity> uiActRef = new WeakReference<>(act);
        final PendingSave finalTask = task;
        Thread worker = new Thread(() -> runSave(appCtx, uiActRef, dstUri, finalTask), "native-save-as");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    public static String normalizeSourcePath(String path) {
        return (path == null || path.trim().isEmpty()) ? "" : (path.startsWith("/") ? path : path.trim());
    }

    public static String resolveFileName(String src, String name, String mime) {
        if (name != null && !name.trim().isEmpty()) return name.trim();
        String raw = src == null ? "" : src.trim();
        if (raw.isEmpty() || raw.startsWith("data:")) {
            String m = mime == null ? "" : mime.trim().toLowerCase(Locale.ROOT);
            int semi = m.indexOf(';');
            if (semi >= 0) m = m.substring(0, semi).trim();
            return switch (m) {
                case "image/png" -> "export.png";
                case "image/jpeg", "image/jpg" -> "export.jpg";
                case "image/webp" -> "export.webp";
                case "image/gif" -> "export.gif";
                case "image/bmp" -> "export.bmp";
                case "image/x-icon", "image/vnd.microsoft.icon" -> "export.ico";
                case "image/svg+xml" -> "export.svg";
                case "image/heic" -> "export.heic";
                case "image/heif" -> "export.heif";
                case "image/avif" -> "export.avif";
                case "text/csv" -> "export.csv";
                case "text/markdown" -> "export.md";
                case "application/zip" -> "export.zip";
                case "application/json" -> "export.json";
                case "text/plain" -> "export.txt";
                default -> "export.bin";
            };
        }
        String clean = raw;
        if (raw.startsWith("/api/") || raw.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) {
            int q = clean.indexOf('?'); if (q >= 0) clean = clean.substring(0, q);
            int h = clean.indexOf('#'); if (h >= 0) clean = clean.substring(0, h);
        }
        while (clean.length() > 1 && clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        int slash = clean.lastIndexOf('/');
        String base = (slash >= 0 && slash + 1 < clean.length()) ? clean.substring(slash + 1) : clean;
        return base.isEmpty() ? "export.bin" : base;
    }

    public static long querySize(ContentResolver cr, Uri uri) {
        if (cr == null || uri == null) return -1L;
        try (Cursor c = cr.query(uri, new String[] { OpenableColumns.SIZE }, null, null, null)) {
            if (c == null || !c.moveToFirst()) return -1L;
            int idx = c.getColumnIndex(OpenableColumns.SIZE);
            return (idx < 0 || c.isNull(idx)) ? -1L : c.getLong(idx);
        } catch (Exception | LinkageError ignored) { /* 查询大小失败时返回 -1L，保守不删 */ return -1L; }
    }

    public static boolean deleteIfEmptyCore(SizeQuery query, DeleteAction action) {
        if (query == null || action == null) return false;
        try { return query.size() == 0L && action.delete(); }
        catch (Exception | LinkageError ignored) { /* 仅 size==0 时安全删空占位文档 */ return false; }
    }

    public static boolean deleteIfEmpty(ContentResolver cr, Uri uri) {
        return cr != null && uri != null
            && deleteIfEmptyCore(() -> querySize(cr, uri), () -> DocumentsContract.deleteDocument(cr, uri));
    }

    static void deleteIfEmptyAsync(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return;
        Context app = ctx.getApplicationContext();
        ContentResolver cr = (app != null ? app : ctx).getContentResolver();
        if (cr == null) return;
        Thread t = new Thread(() -> deleteIfEmpty(cr, uri), "native-save-cleanup");
        t.setDaemon(true);
        t.start();
    }

    public static boolean cleanupFailedDestinationCore(boolean startedEmpty, SizeQuery query, DeleteAction action) {
        if (action == null) return false;
        if (startedEmpty) {
            try { return action.delete(); }
            catch (Exception | LinkageError ignored) { /* 清理新建失败半文件异常时保守忽略 */ return false; }
        }
        return deleteIfEmptyCore(query, action);
    }

    public static boolean cleanupFailedDestination(ContentResolver cr, Uri uri, boolean startedEmpty) {
        return cr != null && uri != null && cleanupFailedDestinationCore(
            startedEmpty, () -> querySize(cr, uri), () -> DocumentsContract.deleteDocument(cr, uri));
    }

    private static void launchPicker(Activity act, PendingSave task, boolean persist) {
        Activity owner = pendingOwner == null ? null : pendingOwner.get();
        if (pending != null && owner != null && !owner.isDestroyed()) {
            notifyResult(act, task.onResult(), false, "busy", NativeTheme.t("正在保存，请稍后再试。"), false);
            return;
        }
        pending = task;
        pendingOwner = new WeakReference<>(act);
        writePersisted(act, persist ? task.sourcePath() : null, task.displayName(), task.mime());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(task.mime()).putExtra(Intent.EXTRA_TITLE, task.displayName());
        try {
            act.startActivityForResult(intent, REQ_NATIVE_SAVE_AS);
        } catch (RuntimeException e) {
            pending = null; pendingOwner = null; writePersisted(act, null, null, null);
            String code = (e.getMessage() == null || e.getMessage().isEmpty()) ? "nopicker" : e.getMessage();
            notifyResult(act, task.onResult(), false, code, UiCopy.saveFailed(code), true);
        }
    }

    private static void runSave(Context appCtx, WeakReference<Activity> uiActRef, Uri dstUri, PendingSave task) {
        ContentResolver cr = appCtx.getContentResolver();
        boolean startedEmpty = querySize(cr, dstUri) == 0L;
        try {
            if (task.rawBytes() != null) writeBytes(cr, dstUri, task.rawBytes());
            else if (task.sourcePath().startsWith("data:")) writeBytes(cr, dstUri, decodeDataUrl(task.sourcePath()));
            else streamGatewayFile(appCtx, cr, dstUri, task.sourcePath());
            ui().post(() -> notifyResult(resolveToastContext(uiActRef, appCtx), task.onResult(), true, task.displayName(),
                NativeTheme.f("已保存「{0}」", task.displayName()), true));
        } catch (Exception e) {
            cleanupFailedDestination(cr, dstUri, startedEmpty);
            String msg = (e.getMessage() == null || e.getMessage().isEmpty()) ? "error" : e.getMessage();
            ui().post(() -> notifyResult(resolveToastContext(uiActRef, appCtx), task.onResult(), false, msg,
                UiCopy.saveFailed(msg), true));
        }
    }

    private static Context resolveToastContext(WeakReference<Activity> uiActRef, Context appCtx) {
        Activity a = uiActRef == null ? null : uiActRef.get();
        return (a != null && !a.isFinishing() && !a.isDestroyed()) ? a : appCtx;
    }

    private static void notifyResult(
        Context ctx, BiConsumer<Boolean, String> onResult, boolean ok, String detail, String toastMsg, boolean longDur
    ) {
        if (onResult != null) onResult.accept(ok, detail);
        else if (longDur) UiToast.showLong(ctx, toastMsg);
        else UiToast.show(ctx, toastMsg);
    }

    private static void writeBytes(ContentResolver cr, Uri dstUri, byte[] bytes) throws IOException {
        try (OutputStream out = cr.openOutputStream(dstUri, "w")) {
            if (out == null) throw new IOException(NativeTheme.t("openOutputStream 返回 null"));
            out.write(bytes); out.flush();
        }
    }

    private static byte[] decodeDataUrl(String dataUrl) throws IOException {
        int comma = dataUrl.indexOf(',');
        if (comma < 5) throw new IOException("invalid data url");
        String meta = dataUrl.substring(5, comma), payload = dataUrl.substring(comma + 1);
        if (meta.toLowerCase(Locale.ROOT).endsWith(";base64")) {
            try { return Base64.decode(payload, Base64.DEFAULT); }
            catch (IllegalArgumentException bad) { throw new IOException("invalid base64 data", bad); }
        }
        return URLDecoder.decode(payload.replace("+", "%2B"), StandardCharsets.UTF_8.name()).getBytes(StandardCharsets.UTF_8);
    }

    private static void streamGatewayFile(Context appCtx, ContentResolver cr, Uri dstUri, String src) throws IOException {
        if (!NativeHostBridge.hasProvedGatewayCredentials()) {
            String err = DevBridgeClient.refreshAndProve(appCtx);
            if (err != null) throw new IOException(err);
        }
        String apiPath = "/api/file?path=" + Uri.encode(src) + "&download=1";
        HttpURLConnection conn = openConn(apiPath);
        try {
            int code = conn.getResponseCode();
            if (code == 401 || code == 403) {
                conn.disconnect();
                String refreshErr = DevBridgeClient.refreshAndProve(appCtx);
                if (refreshErr != null) throw new IOException(refreshErr);
                conn = openConn(apiPath);
                code = conn.getResponseCode();
            }
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = conn.getInputStream(); OutputStream out = cr.openOutputStream(dstUri, "w")) {
                if (out == null) throw new IOException(NativeTheme.t("openOutputStream 返回 null"));
                byte[] buf = new byte[COPY_BUF_BYTES];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                out.flush();
            }
        } finally { conn.disconnect(); }
    }

    private static HttpURLConnection openConn(String apiPath) throws IOException {
        HttpURLConnection conn = NativeHostBridge.openGateway("GET", apiPath, null);
        conn.setConnectTimeout(5000); conn.setReadTimeout(60_000); conn.setUseCaches(false);
        return conn;
    }

    private static String resolveMime(String src, String mime) {
        if (mime != null && !mime.trim().isEmpty()) return mime.trim();
        if (src.startsWith("data:")) {
            int comma = src.indexOf(',');
            if (comma > 5) {
                String meta = src.substring(5, comma);
                int semi = meta.indexOf(';');
                String parsed = (semi >= 0 ? meta.substring(0, semi) : meta).trim();
                if (!parsed.isEmpty()) return parsed;
            }
        }
        if (src.startsWith("/")) return PathTarget.guessMime(src);
        return "application/octet-stream";
    }

    private static void writePersisted(Context ctx, String src, String name, String mime) {
        if (ctx == null) return;
        try {
            SharedPreferences.Editor ed = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit();
            if (src == null || src.isEmpty() || src.length() > 32768) ed.remove(KEY_SRC).remove(KEY_NAME).remove(KEY_MIME).apply();
            else ed.putString(KEY_SRC, src).putString(KEY_NAME, name).putString(KEY_MIME, mime).commit();
        } catch (RuntimeException ignored) { /* 忽略测试环境存储异常 */ }
    }

    private static PendingSave consumePersisted(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            String src = sp.getString(KEY_SRC, ""), name = sp.getString(KEY_NAME, ""), mime = sp.getString(KEY_MIME, "");
            sp.edit().remove(KEY_SRC).remove(KEY_NAME).remove(KEY_MIME).apply();
            if (src != null && !src.isEmpty()) return new PendingSave(src, null, name == null ? "" : name, mime == null ? "" : mime, null);
        } catch (RuntimeException ignored) { /* 忽略测试环境存储异常 */ }
        return null;
    }
}
