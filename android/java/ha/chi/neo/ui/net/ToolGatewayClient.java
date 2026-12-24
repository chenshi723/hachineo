package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Short, allowlisted tool calls and bounded document streams. Callers supply fixed routes, never origins. */
public final class ToolGatewayClient implements AutoCloseable {
    public static final int JSON_LIMIT = 4 * 1024 * 1024;
    private static final Executor DISCONNECT = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "native-tool-disconnect");
        t.setDaemon(true);
        return t;
    });

    public record Reply(int status, Object body) {
        public boolean ok() { return status >= 200 && status < 300; }
        public Map<String, Object> object() { return MiniJson.asObj(body); }
    }
    public record Stream(int status, long length, String range, InputStream body) {}

    private final Context context;
    private final Set<HttpURLConnection> active = new HashSet<>();
    private boolean closed;

    public ToolGatewayClient(Context context) { this.context = context.getApplicationContext(); }

    public Reply json(String method, String path, Map<String, ?> payload, int timeout) throws IOException {
        byte[] bytes = payload == null ? null : JsonWriter.stringify(payload).getBytes(StandardCharsets.UTF_8);
        return jsonBytes(method, path, bytes, "application/json; charset=utf-8", timeout);
    }

    public Reply jsonBytes(String method, String path, byte[] bytes, String contentType, int timeout) throws IOException {
        HttpURLConnection connection = connect(method, path, bytes, contentType, timeout, null);
        try {
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400) throw new IOException("Tool request redirected");
            try (InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                if (input == null) return new Reply(status, Map.of());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int n; (n = input.read(buffer)) != -1;) {
                    checkOpen();
                    if (out.size() + n > JSON_LIMIT) throw new IOException("Tool response too large");
                    out.write(buffer, 0, n);
                }
                if (out.size() == 0) return new Reply(status, Map.of());
                try { return new Reply(status, MiniJson.parse(out.toString("UTF-8"))); }
                catch (IllegalArgumentException invalid) { throw new IOException("Invalid tool response", invalid); }
            }
        } finally { release(connection); }
    }

    public Stream stream(String path, String range, long maxFile) throws IOException {
        if (range != null && !range.matches("bytes=[0-9]{1,12}-[0-9]{0,12}")) throw new IOException("Invalid document range");
        HttpURLConnection connection = connect("GET", path, null, "", 10000, range);
        boolean retain = false;
        try {
            int status = connection.getResponseCode();
            if (status != 200 && status != 206) return new Stream(status, 0, null, null);
            long length = connection.getContentLengthLong();
            String contentRange = connection.getHeaderField("Content-Range");
            if (length < 0 || length > maxFile || status == 206 && !withinRange(contentRange, length, maxFile)) {
                return new Stream(413, 0, null, null);
            }
            InputStream input = connection.getInputStream();
            retain = true;
            return new Stream(status, length, contentRange, new FilterInputStream(input) {
                private long remaining = length;
                @Override public int read(byte[] b, int off, int n) throws IOException {
                    if (n == 0) return 0;
                    if (remaining == 0) return -1;
                    int got = in.read(b, off, (int) Math.min(n, remaining));
                    if (got > 0) remaining -= got;
                    return got;
                }
                @Override public int read() throws IOException {
                    if (remaining == 0) return -1;
                    int byteValue = in.read();
                    if (byteValue >= 0) remaining--;
                    return byteValue;
                }
                @Override public long skip(long n) throws IOException {
                    long count = in.skip(Math.max(0, Math.min(n, remaining)));
                    remaining -= count;
                    return count;
                }
                @Override public int available() throws IOException { return (int) Math.min(in.available(), remaining); }
                @Override public boolean markSupported() { return false; }
                @Override public synchronized void mark(int readLimit) { /* Bound streams are forward-only. */ }
                @Override public synchronized void reset() throws IOException { throw new IOException("Document stream is forward-only"); }
                @Override public void close() {
                    // Disconnect first so a partially read PDF range is not drained on the UI thread.
                    release(connection);
                    try { super.close(); } catch (IOException ignored) { /* The socket is already closed. */ }
                }
            });
        } finally { if (!retain) release(connection); }
    }

    static boolean withinRange(String value, long length, long limit) {
        if (value == null || !value.matches("bytes [0-9]{1,12}-[0-9]{1,12}/[0-9]{1,12}")) return false;
        int dash = value.indexOf('-'), slash = value.indexOf('/');
        long begin = Long.parseLong(value.substring(6, dash));
        long end = Long.parseLong(value.substring(dash + 1, slash));
        long total = Long.parseLong(value.substring(slash + 1));
        return end >= begin && end < total && end - begin + 1 == length && total <= limit;
    }

    private HttpURLConnection connect(String method, String path, byte[] bytes, String type, int timeout,
                                      String range) throws IOException {
        if (!path.startsWith("/api/") || path.indexOf('#') >= 0 || path.indexOf('\\') >= 0
                || path.indexOf('\r') >= 0 || path.indexOf('\n') >= 0) throw new IOException("Invalid tool route");
        checkOpen();
        if (!NativeHostBridge.hasGatewayCredentials()) refresh();
        // Validate the current listener before sending a body. Mutations are never automatically repeated.
        if (!"GET".equals(method) && !NativeHostBridge.proveGateway(true)) refresh();
        HttpURLConnection first = connectOnce(method, path, bytes, type, timeout, range);
        try {
            int status = first.getResponseCode();
            if (!"GET".equals(method) || status != 401 && status != 403) return first;
        } catch (IOException e) { release(first); throw e; }
        release(first);
        refresh();
        return connectOnce(method, path, bytes, type, timeout, range);
    }

    private HttpURLConnection connectOnce(String method, String path, byte[] bytes, String type,
                                          int timeout, String range) throws IOException {
        checkOpen();
        HttpURLConnection connection = NativeHostBridge.openGateway(method, path, bytes);
        synchronized (this) {
            if (closed) { connection.disconnect(); throw new InterruptedIOException("Tool closed"); }
            active.add(connection);
        }
        try {
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(timeout);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (range != null) connection.setRequestProperty("Range", range);
            if (bytes != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", type);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (var output = connection.getOutputStream()) { output.write(bytes); }
            }
            return connection;
        } catch (IOException | RuntimeException error) { release(connection); throw error; }
    }

    private void refresh() throws IOException {
        checkOpen();
        if (DevBridgeClient.refreshAndProve(context) != null) throw new IOException("Tool gateway unavailable");
        checkOpen();
    }

    private synchronized void checkOpen() throws InterruptedIOException {
        if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Tool closed");
    }

    private void release(HttpURLConnection connection) {
        synchronized (this) { active.remove(connection); }
        connection.disconnect();
    }

    @Override public void close() {
        Set<HttpURLConnection> connections;
        synchronized (this) {
            if (closed) return;
            closed = true;
            connections = new HashSet<>(active);
            active.clear();
        }
        if (!connections.isEmpty()) DISCONNECT.execute(() -> connections.forEach(HttpURLConnection::disconnect));
    }
}
