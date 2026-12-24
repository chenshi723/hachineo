package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;
import ha.chi.neo.ui.model.WorkspaceArchiveModels;
import ha.chi.neo.ui.model.WorkspaceFiles;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Signed GETs only, with independent byte caps even if the gateway ignores the requested Range. */
public final class WorkspaceFileClient {
    private static final int JSON_BYTES = 5 * 1024 * 1024;
    private static final int ERROR_BYTES = 4096;
    private static final int ARCHIVE_READ_TIMEOUT_MS = 65_000;
    public static final long DEFAULT_ARCHIVE_TIMEOUT_MS = 60_000L;
    private static final long ARCHIVE_POLL_MS = 400L;
    private final Context context;
    private volatile List<String> cachedArcEncodings;

    public record Stat(String path, boolean dir, String kind, long size, boolean readonly) {}
    public record ArchiveOpen(WorkspaceArchiveModels.ArchiveInfo info, WorkspaceArchiveModels.EntryPage page) {}
    public record ArchiveJob(String id, String state, String error, boolean wrongPassword, int pct, String dest) {
        public boolean isRunning() { return "running".equals(state); }
        public boolean isDone() { return "done".equals(state); }
        public boolean isCancelled() { return "cancelled".equals(state) || "canceled".equals(state); }
    }

    record Sample(byte[] bytes, boolean partial) {
        String utf8() { return new String(bytes, StandardCharsets.UTF_8); }
    }
    record Reply(int status, Sample sample) {
        boolean ok() { return status == 200 || status == 206; }
    }
    @FunctionalInterface interface IoSupplier<T> { T get() throws IOException; }
    @FunctionalInterface interface IoRunnable { void run() throws IOException; }

    public WorkspaceFileClient(Context context) { this.context = context.getApplicationContext(); }

    public WorkspaceFiles.Directory list(String path) throws IOException {
        return list(path, false);
    }

    public WorkspaceFiles.Directory list(String path, boolean hidden) throws IOException {
        return WorkspaceFiles.parseDirectory(json(WorkspaceFiles.listRequest(path, hidden)));
    }

    public WorkspaceFiles.Document file(String path) throws IOException {
        Reply reply = request(WorkspaceFiles.fileRequest(path), WorkspaceFiles.MAX_PREVIEW_BYTES, true);
        try {
            return WorkspaceFiles.decodeFile(path, reply.sample().bytes(), reply.sample().partial());
        } catch (CharacterCodingException e) {
            throw new IOException(NativeHostBridge.t("只支持预览 UTF-8 文本"), e);
        }
    }

    public WorkspaceFiles.Document diff(String path) throws IOException {
        String request;
        try {
            request = WorkspaceFiles.diffRequest(path);
        } catch (IllegalArgumentException e) {
            throw new IOException(NativeHostBridge.t("这个文件名暂不支持查看改动"), e);
        }
        return WorkspaceFiles.parseDiff(path, json(request));
    }

    public Stat stat(String path) throws IOException {
        if (path == null || path.trim().isEmpty()) throw new IOException("Path is empty");
        String q = "/api/file/stat?path=" + URLEncoder.encode(path, "UTF-8");
        var obj = MiniJson.asObj(MiniJson.parse(json(q)));
        String resolved = MiniJson.str(obj, "path", path);
        boolean dir = MiniJson.bool(obj, "dir", false);
        String kind = MiniJson.str(obj, "kind", "");
        long size = MiniJson.numLong(obj, "size", 0L);
        boolean readonly = MiniJson.bool(obj, "readonly", false);
        return new Stat(resolved, dir, kind, size, readonly);
    }

    public ArchiveJob createZipArchive(List<String> items, String dest) throws IOException {
        return awaitArchiveJob(startZipArchive(items, dest), DEFAULT_ARCHIVE_TIMEOUT_MS);
    }

    public ArchiveJob startZipArchive(List<String> items, String dest) throws IOException {
        if (items == null || items.isEmpty() || dest == null || dest.trim().isEmpty()) {
            throw new IOException("Invalid archive request");
        }
        String raw = postJson("/api/arc/create", Map.of("items", items, "dest", dest.trim(), "format", "zip"));
        return parseArchiveJob(raw);
    }

    public ArchiveJob extractArchive(String path, String dest) throws IOException {
        return awaitArchiveJob(startExtractArchive(path, dest), DEFAULT_ARCHIVE_TIMEOUT_MS);
    }

    public ArchiveJob startExtractArchive(String path, String dest) throws IOException {
        if (path == null || path.trim().isEmpty() || dest == null || dest.trim().isEmpty()) {
            throw new IOException("Invalid archive extract request");
        }
        String raw = postJson("/api/arc/extract", Map.of("path", path.trim(), "dest", dest.trim()));
        return parseArchiveJob(raw);
    }

    public ArchiveJob startCreateArchive(WorkspaceArchiveModels.CreateRequest req) throws IOException {
        if (req == null) throw new IOException("Invalid archive create request");
        return parseArchiveJob(postJson("/api/arc/create", req.toPayload(), 20_000));
    }

    public ArchiveJob startExtractArchive(WorkspaceArchiveModels.ExtractRequest req) throws IOException {
        if (req == null) throw new IOException("Invalid archive extract request");
        return parseArchiveJob(postJson("/api/arc/extract", req.toPayload(), 20_000));
    }

    public boolean cancelArchiveJob(String jobId) throws IOException {
        if (jobId == null || jobId.trim().isEmpty()) throw new IOException("Missing archive job id");
        Reply reply = postJsonReply("/api/arc/cancel", Map.of("id", jobId.trim()), 10_000);
        if (reply.status() == 404) return false;
        if (reply.status() < 200 || reply.status() >= 300) throw new IOException(message(reply));
        return true;
    }

    public WorkspaceArchiveModels.ArchiveInfo archiveInfo(String path, String password) throws IOException {
        if (path == null || path.trim().isEmpty()) {
            WorkspaceArchiveModels.ArchiveInfo cap = WorkspaceArchiveModels.parseInfo(json("/api/arc/info"), "");
            if (!cap.encodings().isEmpty()) cachedArcEncodings = cap.encodings();
            return cap;
        }
        return archiveOpen(path, "", password, "auto").info();
    }

    public ArchiveOpen archiveOpen(String path, String subDir, String password, String encoding) throws IOException {
        if (path == null || path.trim().isEmpty()) throw new IOException("Archive path is empty");
        List<String> encs = archiveEncodings();
        String p = path.trim(), dir = subDir == null ? "" : subDir.trim();
        Map<String, Object> body = archiveQueryBody(p, password, encoding);
        body.put("dir", dir);
        String raw = postJson("/api/arc/list", body, ARCHIVE_READ_TIMEOUT_MS);
        return new ArchiveOpen(
            WorkspaceArchiveModels.parseInfo(raw, p).withEncodings(encs),
            WorkspaceArchiveModels.parseList(raw, p, dir)
        );
    }

    private List<String> archiveEncodings() throws IOException {
        List<String> cached = cachedArcEncodings;
        if (cached != null) return cached;
        List<String> fetched = WorkspaceArchiveModels.parseInfo(json("/api/arc/info"), "").encodings();
        if (!fetched.isEmpty()) cachedArcEncodings = fetched;
        return fetched;
    }

    public WorkspaceArchiveModels.EntryPage archiveList(String path, String subDir, String password, String encoding) throws IOException {
        if (path == null || path.trim().isEmpty()) throw new IOException("Archive path is empty");
        String p = path.trim(), dir = subDir == null ? "" : subDir.trim();
        Map<String, Object> body = archiveQueryBody(p, password, encoding);
        body.put("dir", dir);
        return WorkspaceArchiveModels.parseList(postJson("/api/arc/list", body, ARCHIVE_READ_TIMEOUT_MS), p, dir);
    }

    public WorkspaceArchiveModels.PreviewResult archivePreview(String path, String entryPath, String password, String encoding) throws IOException {
        if (path == null || path.trim().isEmpty() || entryPath == null || entryPath.trim().isEmpty()) {
            throw new IOException("Invalid archive preview request");
        }
        Map<String, Object> body = archiveQueryBody(path.trim(), password, encoding);
        body.put("entry", entryPath.trim());
        Reply reply = postJsonReply("/api/arc/preview", body, ARCHIVE_READ_TIMEOUT_MS);
        if (reply.status() == 401) {
            try {
                WorkspaceArchiveModels.PreviewResult pwRes = WorkspaceArchiveModels.parsePreview(reply.sample().utf8(), entryPath.trim());
                if (pwRes.needsPassword()) return pwRes;
            } catch (IllegalArgumentException ignored) { /* 非口令 JSON 401 回落到通用 HTTP 报错 */ }
        }
        if (reply.status() < 200 || reply.status() >= 300) throw new IOException(message(reply));
        if (reply.sample().partial()) throw new IOException(NativeHostBridge.t("响应太大，无法预览"));
        WorkspaceArchiveModels.PreviewResult res = WorkspaceArchiveModels.parsePreview(reply.sample().utf8(), entryPath.trim());
        if (res.ok() && !res.tempPath().isEmpty() && !res.binary() && !res.nestedArchive() && res.text().isEmpty()) {
            Reply fileReply = request(WorkspaceFiles.fileRequest(res.tempPath()), WorkspaceFiles.MAX_PREVIEW_BYTES, true);
            try {
                WorkspaceFiles.Document doc = WorkspaceFiles.decodeFile(
                    res.tempPath(), fileReply.sample().bytes(), fileReply.sample().partial());
                return res.withText(doc.block().code(), doc.partial());
            } catch (CharacterCodingException e) {
                return res.asBinary();
            }
        }
        return res;
    }

    private static Map<String, Object> archiveQueryBody(String path, String password, String encoding) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", path);
        body.put("enc", encoding == null || encoding.trim().isEmpty() ? "auto" : encoding.trim());
        if (password != null && !password.isEmpty()) body.put("password", password);
        return body;
    }

    public ArchiveJob getArchiveJob(String jobId) throws IOException {
        if (jobId == null || jobId.trim().isEmpty()) throw new IOException("Missing archive job id");
        String q = "/api/arc/job?id=" + URLEncoder.encode(jobId.trim(), "UTF-8");
        return parseArchiveJob(json(q));
    }

    public ArchiveJob awaitArchiveJob(String jobId, long timeoutMs) throws IOException {
        if (jobId == null || jobId.trim().isEmpty()) throw new IOException("Missing archive job id");
        return awaitArchiveJob(new ArchiveJob(jobId.trim(), "running", "", false, 0, ""), timeoutMs);
    }

    public ArchiveJob awaitArchiveJob(ArchiveJob initial, long timeoutMs) throws IOException {
        ArchiveJob cur = initial;
        if (cur == null) throw new IOException("Missing archive job");
        if (!cur.isRunning()) return verifyTerminalArchiveJob(cur);
        if (cur.id().isEmpty()) throw new IOException("Missing archive job id");
        long deadline = System.nanoTime() + Math.max(1000L, timeoutMs) * 1_000_000L;
        while (true) {
            checkInterrupted();
            long remainMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (remainMs <= 0L) throw new IOException(NativeHostBridge.t("超时"));
            try {
                Thread.sleep(Math.min(ARCHIVE_POLL_MS, remainMs));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Archive job cancelled");
            }
            cur = getArchiveJob(cur.id());
            if (!cur.isRunning()) return verifyTerminalArchiveJob(cur);
        }
    }

    public static ArchiveJob parseArchiveJob(String rawJson) throws IOException {
        try {
            var obj = MiniJson.asObj(MiniJson.parse(rawJson));
            String id = MiniJson.str(obj, "id", "").trim();
            String state = MiniJson.str(obj, "state", "").trim();
            String error = MiniJson.str(obj, "error", "").trim();
            boolean wrongPw = MiniJson.bool(obj, "wrongPassword", false);
            int pct = (int) MiniJson.numLong(obj, "pct", 0L);
            String dest = MiniJson.str(obj, "dest", "").trim();
            return new ArchiveJob(id, state, error, wrongPw, pct, dest);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid archive job response", e);
        }
    }

    public static ArchiveJob verifyTerminalArchiveJob(ArchiveJob job) throws IOException {
        if (job == null) throw new IOException("Missing archive job");
        if (job.isDone()) return job;
        if (job.isCancelled()) throw new IOException(NativeHostBridge.t("已取消"));
        String err = job.error();
        if (job.wrongPassword() && err.isEmpty()) err = NativeHostBridge.t("输入解压密码");
        if (err.isEmpty()) err = NativeHostBridge.t("操作失败");
        throw new IOException(err);
    }

    public void createFile(String path) throws IOException { postMutation(WorkspaceFiles.newFileRequest(path)); }
    public void mkdir(String path) throws IOException { postMutation(WorkspaceFiles.mkdirRequest(path)); }
    public void rename(String from, String newName) throws IOException { postMutation(WorkspaceFiles.renameRequest(from, newName)); }
    public void delete(String path) throws IOException { postMutation(WorkspaceFiles.deleteRequest(path)); }

    private String postJson(String path, Map<String, Object> payload) throws IOException {
        return postJson(path, payload, 20_000);
    }

    private String postJson(String path, Map<String, Object> payload, int timeoutMs) throws IOException {
        Reply reply = postJsonReply(path, payload, timeoutMs);
        if (reply.status() < 200 || reply.status() >= 300) throw new IOException(message(reply));
        if (reply.sample().partial()) throw new IOException(NativeHostBridge.t("响应太大，无法预览"));
        return reply.sample().utf8();
    }

    private Reply postJsonReply(String path, Map<String, Object> payload, int timeoutMs) throws IOException {
        byte[] body = JsonWriter.stringify(payload).getBytes(StandardCharsets.UTF_8);
        if (!NativeHostBridge.hasGatewayCredentials()) refresh();
        if (!NativeHostBridge.proveGateway(true)) {
            refresh();
            if (!NativeHostBridge.proveGateway(true)) throw new IOException(NativeHostBridge.t("网关未就绪"));
        }
        return sendPostJson(path, body, timeoutMs);
    }

    private static Reply sendPostJson(String path, byte[] body, int timeoutMs) throws IOException {
        checkInterrupted();
        HttpURLConnection conn = NativeHostBridge.openGateway("POST", path, body);
        try {
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(Math.max(3000, timeoutMs));
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            String lang = NativeHostBridge.lang();
            if (lang != null && !lang.isEmpty()) conn.setRequestProperty("X-CC-Lang", lang);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int status = conn.getResponseCode();
            boolean ok = status >= 200 && status < 300;
            try (InputStream stream = ok ? conn.getInputStream() : conn.getErrorStream()) {
                return new Reply(status, readCapped(stream, ok ? JSON_BYTES : ERROR_BYTES));
            }
        } finally {
            conn.disconnect();
        }
    }

    private void postMutation(String path) throws IOException {
        if (!NativeHostBridge.hasGatewayCredentials()) refresh();
        if (!NativeHostBridge.proveGateway(true)) {
            refresh();
            if (!NativeHostBridge.proveGateway(true)) throw new IOException(NativeHostBridge.t("网关未就绪"));
        }
        HttpURLConnection conn = NativeHostBridge.openGateway("POST", path, new byte[0]);
        try {
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(12000);
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(0);
            int status = conn.getResponseCode();
            boolean ok = status >= 200 && status < 300;
            try (InputStream stream = ok ? conn.getInputStream() : conn.getErrorStream()) {
                Sample sample = readCapped(stream, ERROR_BYTES);
                if (!ok) throw new IOException(message(new Reply(status, sample)));
            }
        } finally {
            conn.disconnect();
        }
    }

    private String json(String path) throws IOException {
        Reply reply = request(path, JSON_BYTES, false);
        if (reply.sample().partial()) throw new IOException(NativeHostBridge.t("响应太大，无法预览"));
        return reply.sample().utf8();
    }

    private Reply request(String path, int cap, boolean useRange) throws IOException {
        boolean renewed = false;
        if (!NativeHostBridge.hasGatewayCredentials()) {
            refresh();
            renewed = true;
        }
        return requestWith(() -> read(path, cap, useRange), this::refresh, renewed);
    }

    static Reply requestWith(IoSupplier<Reply> readFn, IoRunnable refreshFn, boolean initialRenewed) throws IOException {
        boolean renewed = initialRenewed;
        Reply reply;
        try {
            reply = readFn.get();
        } catch (IOException e) {
            DevBridgeClient.ReadFailureKind kind = DevBridgeClient.classifyReadException(
                e, Thread.currentThread().isInterrupted());
            if (!DevBridgeClient.shouldAutoRetryRead("GET", kind, renewed)) throw e;
            refreshFn.run();
            renewed = true;
            reply = readFn.get();
        }
        if (!renewed && DevBridgeClient.shouldAutoRetryRead(
                "GET", DevBridgeClient.classifyReadStatus(reply.status(), false), renewed)) {
            refreshFn.run();
            reply = readFn.get();
        }
        if (reply.ok()) return reply;
        throw new IOException(message(reply));
    }

    private void refresh() throws IOException {
        checkInterrupted();
        String error = DevBridgeClient.refreshAndProve(context);
        if (error != null) throw new IOException(error);
    }

    private static Reply read(String path, int cap, boolean useRange) throws IOException {
        checkInterrupted();
        HttpURLConnection connection = NativeHostBridge.openGateway("GET", path, null);
        try {
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(8000);
            connection.setUseCaches(false);
            if (useRange) connection.setRequestProperty("Range", "bytes=0-" + (cap - 1));
            int status = connection.getResponseCode();
            boolean success = status == 200 || status == 206;
            try (InputStream stream = success ? connection.getInputStream() : connection.getErrorStream()) {
                Sample sample = readCapped(stream, success ? cap : ERROR_BYTES);
                if (status == 206 && useRange && rangeHasMore(connection.getHeaderField("Content-Range"), sample.bytes().length)) {
                    sample = new Sample(sample.bytes(), true);
                }
                return new Reply(status, sample);
            }
        } finally {
            connection.disconnect();
        }
    }

    static boolean rangeHasMore(String contentRange, int received) {
        // The request always starts at zero. Only a matching positive byte count proves completeness.
        return received <= 0 || !("bytes 0-" + (received - 1) + "/" + received).equals(contentRange);
    }

    private static Sample readCapped(InputStream stream, int max) throws IOException {
        if (stream == null) return new Sample(new byte[0], false);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 8192));
        byte[] buffer = new byte[8192];
        int left = max;
        while (left > 0) {
            checkInterrupted();
            int count = stream.read(buffer, 0, Math.min(left, buffer.length));
            if (count < 0) return new Sample(out.toByteArray(), false);
            if (count == 0) throw new IOException("Incomplete gateway response");
            out.write(buffer, 0, count);
            left -= count;
        }
        checkInterrupted();
        return new Sample(out.toByteArray(), stream.read() != -1);
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Preview cancelled");
    }

    private static String message(Reply reply) {
        try {
            var body = MiniJson.asObj(MiniJson.parse(reply.sample().utf8()));
            String error = MiniJson.str(body, "message", "");
            if (error.trim().isEmpty()) error = MiniJson.str(body, "error", "");
            if (!error.trim().isEmpty()) return error;
        } catch (IllegalArgumentException ignored) { /* Non-JSON errors fall back to the status. */ }
        return "HTTP " + reply.status();
    }
}
