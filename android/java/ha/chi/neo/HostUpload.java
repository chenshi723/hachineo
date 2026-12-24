package ha.chi.neo;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import ha.chi.neo.ui.model.MiniJson;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * 根包内聚的 URI 两遍流式上传实现（R-91）：
 * 独占暂存分片、剩余空间检查、可选图片转码（HEIF/AVIF → JPEG）、固定长度流式传输、
 * 401/403 单次鉴权重试、受限回执解析与两层 finally 临时文件清理。
 * 仅由 NativeHostBridge 委托调用，不反向引用 NativeHostBridge。
 */
final class HostUpload {
    static final long MAX_STREAM_UPLOAD_BYTES = 4L << 30;
    static final int MAX_UPLOAD_RESPONSE_BYTES = 256 << 10;
    private static final int MAX_ERROR_RESPONSE_BYTES = 64 << 10;
    private static final int STREAM_BUF_BYTES = 64 * 1024;
    private static final long SPACE_RESERVE_BYTES = 128L << 20;
    private static final long SPACE_CHECK_STEP_BYTES = 64L << 20;
    private static final long STALE_PART_AGE_MS = 2L * 3600L * 1000L;

    record Result(String path, String name, String kind, long size) {}

    static final class HttpStatusException extends IOException {
        final int statusCode;

        HttpStatusException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }

    interface SourceOpener {
        InputStream open() throws IOException;
    }

    interface Transcoder {
        ImageTranscode.PreparedUpload maybeTranscode(File part, String displayName, long totalBytes) throws IOException;
    }

    interface ConnectionOpener {
        HttpURLConnection open(String method, String pathAndQuery, String bodySha256Hex) throws IOException;
    }

    private HostUpload() {}

    static Result uploadContentUri(
        Context ctx, Uri uri, String safeName, BooleanSupplier refreshAuthOn401
    ) throws IOException {
        if (ctx == null || uri == null) throw new IOException("empty uri");
        File spoolDir = new File(ctx.getCacheDir(), "upload_tmp");
        long knownSize = queryContentSize(ctx, uri);
        return uploadStream(
            spoolDir,
            safeName,
            knownSize,
            MAX_STREAM_UPLOAD_BYTES,
            SPACE_RESERVE_BYTES,
            () -> ctx.getContentResolver().openInputStream(uri),
            (part, name, total) -> ImageTranscode.maybeTranscodeToJpeg(ctx, uri, part, name, total),
            Env::gatewayWithBodySha,
            refreshAuthOn401
        );
    }

    static Result uploadStream(
        File spoolDir,
        String displayName,
        long knownSize,
        long maxUploadBytes,
        long spaceReserveBytes,
        SourceOpener sourceOpener,
        Transcoder transcoder,
        ConnectionOpener connectionOpener,
        BooleanSupplier refreshAuthOn401
    ) throws IOException {
        if (spoolDir == null || sourceOpener == null || connectionOpener == null) {
            throw new IOException("empty upload source");
        }
        String safeName = (displayName == null || displayName.trim().isEmpty())
            ? "upload.bin" : displayName.trim();
        cleanStaleUploadParts(spoolDir);
        if (!spoolDir.isDirectory() && !spoolDir.mkdirs()) {
            throw new IOException(Tr.t("建不了暂存目录"));
        }
        if (knownSize > maxUploadBytes) {
            throw new IOException(Tr.t("文件超过 4 GB，没收"));
        }
        if (knownSize > 0 && spaceReserveBytes > 0) {
            long usable = spoolDir.getUsableSpace();
            if (usable < spaceReserveBytes || usable - spaceReserveBytes < knownSize) {
                throw new IOException(Tr.t("存储空间不够了"));
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("upload cancelled");
        }
        File part = new File(spoolDir, UUID.randomUUID().toString() + ".part");
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        long total = 0;
        long nextSpaceCheck = SPACE_CHECK_STEP_BYTES;
        try {
            try (InputStream in = sourceOpener.open();
                 OutputStream out = new FileOutputStream(part)) {
                if (in == null) throw new IOException("无法读取所选文件");
                byte[] buf = new byte[STREAM_BUF_BYTES];
                for (int n; (n = in.read(buf)) != -1; ) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("upload cancelled");
                    }
                    if (n == 0) continue;
                    if (n > maxUploadBytes - total) {
                        throw new IOException(Tr.t("文件超过 4 GB，没收"));
                    }
                    total += n;
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                    if (spaceReserveBytes > 0 && total >= nextSpaceCheck) {
                        nextSpaceCheck = total + SPACE_CHECK_STEP_BYTES;
                        if (spoolDir.getUsableSpace() < spaceReserveBytes) {
                            throw new IOException(Tr.t("存储空间不够了"));
                        }
                    }
                }
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("upload cancelled");
            }
            String shaHex = hexBytes(md.digest());
            File uploadFile = part;
            String uploadName = safeName;
            long uploadLen = total;
            ImageTranscode.PreparedUpload converted = transcoder == null
                ? null : transcoder.maybeTranscode(part, safeName, total);
            if (converted != null && converted.file() != null) {
                uploadFile = converted.file();
                uploadName = converted.displayName();
                shaHex = converted.shaHex();
                uploadLen = converted.totalBytes();
            }
            try {
                return uploadPreparedFileWithRetry(
                    uploadFile, uploadName, shaHex, uploadLen, connectionOpener, refreshAuthOn401);
            } finally {
                if (uploadFile != part && uploadFile.exists() && !uploadFile.delete()) {
                    /* 清理转码临时 JPG 文件 */
                }
            }
        } finally {
            if (part.exists() && !part.delete()) {
                /* 清理流式上传临时分片文件 */
            }
        }
    }

    static Result uploadPreparedFileWithRetry(
        File file,
        String displayName,
        String shaHex,
        long totalBytes,
        ConnectionOpener connectionOpener,
        BooleanSupplier refreshAuthOn401
    ) throws IOException {
        try {
            return uploadPreparedFileOnce(file, displayName, shaHex, totalBytes, connectionOpener);
        } catch (HttpStatusException hse) {
            if ((hse.statusCode == 401 || hse.statusCode == 403)
                && refreshAuthOn401 != null
                && refreshAuthOn401.getAsBoolean()) {
                return uploadPreparedFileOnce(file, displayName, shaHex, totalBytes, connectionOpener);
            }
            throw hse;
        }
    }

    static Result uploadPreparedFileOnce(
        File file,
        String displayName,
        String shaHex,
        long totalBytes,
        ConnectionOpener connectionOpener
    ) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("upload cancelled");
        }
        String encoded = encodeQueryParam(displayName);
        HttpURLConnection conn = connectionOpener.open("POST", "/api/upload?name=" + encoded, shaHex);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(120_000);
        conn.setUseCaches(false);
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(totalBytes);
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        try {
            byte[] buf = new byte[STREAM_BUF_BYTES];
            long sent = 0;
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = conn.getOutputStream()) {
                for (int n; (n = in.read(buf)) != -1; ) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("upload cancelled");
                    }
                    if (n == 0) continue;
                    if (n > totalBytes - sent) {
                        throw new IOException("upload source changed during transfer");
                    }
                    out.write(buf, 0, n);
                    sent += n;
                }
                if (sent != totalBytes) {
                    throw new IOException("upload source truncated during transfer");
                }
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String err = extractUploadError(conn.getErrorStream(), code);
                throw new HttpStatusException(code, err);
            }
            byte[] respBytes = readStreamBounded(
                conn.getInputStream(), MAX_UPLOAD_RESPONSE_BYTES, "上传回执超过大小上限");
            return parseUploadResponse(respBytes, displayName, totalBytes);
        } finally {
            conn.disconnect();
        }
    }

    static Result parseUploadResponse(byte[] respBytes, String fallbackName, long fallbackSize) throws IOException {
        Object parsed;
        try {
            parsed = MiniJson.parse(new String(respBytes, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new IOException("upload response parse failed", e);
        }
        if (!(parsed instanceof Map<?, ?>)) {
            throw new IOException("upload response parse failed");
        }
        Map<String, Object> jo = MiniJson.asObj(parsed);
        String p = MiniJson.str(jo, "path", "");
        if (p.isEmpty()) throw new IOException("网关未返回文件路径");
        String name = MiniJson.str(jo, "name", fallbackName);
        String kind = MiniJson.str(jo, "kind", "");
        long size = MiniJson.numLong(jo, "size", fallbackSize);
        return new Result(p, name, kind, size);
    }

    static String extractUploadError(InputStream errStream, int code) {
        if (errStream == null) return "HTTP " + code;
        try {
            byte[] b = readStreamBounded(errStream, MAX_ERROR_RESPONSE_BYTES, "error too large");
            String body = new String(b, StandardCharsets.UTF_8);
            Object parsed = MiniJson.parse(body);
            if (parsed instanceof Map<?, ?>) {
                Map<String, Object> jo = MiniJson.asObj(parsed);
                String msg = MiniJson.str(jo, "message", "");
                if (!msg.isEmpty()) return msg;
                String err = MiniJson.str(jo, "error", "");
                if (!err.isEmpty()) return err;
            }
        } catch (Exception ignored) { /* 非 JSON 错误体退回状态码 */ }
        return "HTTP " + code;
    }

    static void cleanStaleUploadParts(File spoolDir) {
        if (spoolDir == null || !spoolDir.isDirectory()) return;
        File[] files = spoolDir.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - STALE_PART_AGE_MS;
        for (File f : files) {
            if (f != null && f.isFile() && f.lastModified() < cutoff) {
                String n = f.getName();
                if (n.endsWith(".part") || n.endsWith(".part.jpg")) {
                    if (!f.delete()) { /* 忽略清理临时文件失败 */ }
                }
            }
        }
    }

    static String encodeQueryParam(String raw) throws IOException {
        String s = raw == null ? "" : raw;
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    private static long queryContentSize(Context ctx, Uri uri) {
        if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null) {
            return new File(uri.getPath()).length();
        }
        try (Cursor c = ctx.getContentResolver().query(
            uri, new String[] { OpenableColumns.SIZE }, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { /* 部分 Provider 不支持 SIZE 列 */ }
        return -1L;
    }

    static String hexBytes(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }

    static void checkNotOwnPrivateUri(Context ctx, Uri uri) throws IOException {
        if (ctx == null || uri == null) throw new IOException("empty uri");
        String sc = uri.getScheme();
        if ("content".equalsIgnoreCase(sc)) {
            if (MainActivity.isOwnAuthority(uri.getAuthority(), uri.getHost(), ctx.getPackageName())
                || MainActivity.isOwnAuthority(uri.getAuthority(), uri.getHost(), AppConfig.MAIN_PKG)) {
                throw new IOException(Tr.t("不收本应用私有目录里的文件"));
            }
            return;
        }
        if ("file".equalsIgnoreCase(sc) && uri.getPath() != null) {
            try (android.os.ParcelFileDescriptor pfd = android.os.ParcelFileDescriptor.open(
                new File(uri.getPath()), android.os.ParcelFileDescriptor.MODE_READ_ONLY)) {
                String real = android.system.Os.readlink("/proc/self/fd/" + pfd.getFd());
                String q = java.util.regex.Pattern.quote(ctx.getPackageName());
                String mq = java.util.regex.Pattern.quote(AppConfig.MAIN_PKG);
                String pkgPat = "(?:" + q + "|" + mq + ")";
                String dd = ctx.getApplicationInfo().dataDir;
                if (real.matches("(/mnt/expand/[^/]+)?/data/(data|user(_de)?/\\d+)/" + pkgPat + "(/.*)?|/mnt/expand/[^/]+/(user|user_de)/\\d+/" + pkgPat + "(/.*)?")
                    || (dd != null && (real.equals(dd) || real.startsWith(dd + "/")))) {
                    throw new IOException(Tr.t("不收本应用私有目录里的文件"));
                }
            } catch (IOException ioe) {
                throw ioe;
            } catch (Exception e) {
                throw new IOException(Tr.t("读不了这个文件"), e);
            }
        }
    }

    static byte[] readStreamBounded(InputStream in, int maxBytes, String errMsg) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int total = 0;
        try (InputStream s = in) {
            for (int n; (n = s.read(buf)) != -1; ) {
                if (n == 0) continue;
                if (n > maxBytes - total) throw new IOException(errMsg);
                total += n;
                bo.write(buf, 0, n);
            }
        }
        return bo.toByteArray();
    }
}
