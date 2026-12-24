package ha.chi.neo.ui.net;

import android.content.Context;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.JsonWriter;
import ha.chi.neo.ui.model.MiniJson;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** The existing PTY API, with per-request signatures and no retries of ambiguous writes. */
public final class TerminalGatewayClient {
    private static final String PREFIX = "/api/term/";
    private static final int MAX_JSON = 32 * 1024;
    public static final int MAX_INPUT = 64 * 1024;
    private static final Executor DISCONNECT = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "terminal-disconnect");
        thread.setDaemon(true);
        return thread;
    });

    public record Session(String id, String title, boolean alive) {
        public Session ended() { return alive ? new Session(id, title, false) : this; }
    }
    public record Listing(boolean available, List<Session> sessions) {}

    public static final class Failure extends IOException {
        public final int status;
        Failure(int status) {
            super("Terminal gateway status " + status);
            this.status = status;
        }
    }

    private final Context context;

    public TerminalGatewayClient(Context context) { this.context = context.getApplicationContext(); }

    public Listing list() throws IOException {
        Map<String, Object> reply = json("GET", PREFIX + "list", null);
        if (!(reply.get("available") instanceof Boolean available) || !(reply.get("terms") instanceof List<?> terms)
                || terms.size() > 8) throw new Failure(502);
        List<Session> sessions = new ArrayList<>();
        for (Object term : terms) sessions.add(session(term));
        return new Listing(available, List.copyOf(sessions));
    }

    public Session create(int cols, int rows) throws IOException {
        return create(cols, rows, "", "");
    }

    public Session create(int cols, int rows, String cwd) throws IOException {
        return create(cols, rows, cwd, "");
    }

    public Session create(int cols, int rows, String cwd, String login) throws IOException {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("cols", Math.min(500, Math.max(20, cols)));
        body.put("rows", Math.min(300, Math.max(5, rows)));
        if (cwd != null && cwd.startsWith("/")) body.put("cwd", cwd);
        if (login != null && !login.trim().isEmpty()) body.put("login", login.trim());
        return session(json("POST", PREFIX + "new", body).get("term"));
    }

    public void send(String id, String input) throws IOException {
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_INPUT) throw new Failure(413);
        request("POST", path(id, "in"), bytes, "application/octet-stream");
    }

    public void resize(String id, int cols, int rows) throws IOException {
        json("POST", path(id, "resize"), size(cols, rows));
    }

    public void finish(String id) throws IOException { json("POST", path(id, "kill"), Map.of()); }

    private static Map<String, Integer> size(int cols, int rows) {
        return Map.of("cols", Math.min(500, Math.max(20, cols)), "rows", Math.min(300, Math.max(5, rows)));
    }

    private static Session session(Object value) throws IOException {
        Map<String, Object> object = MiniJson.asObj(value);
        String id = MiniJson.str(object, "id", "");
        if (!validId(id) || !(object.get("alive") instanceof Boolean alive)) throw new Failure(502);
        String title = MiniJson.str(object, "title", "");
        return new Session(id, title.substring(0, Math.min(40, title.length())), alive);
    }

    private static boolean validId(String id) { return id.matches("[0-9a-z]{1,40}"); }

    private static String path(String id, String operation) throws IOException {
        if (!validId(id)) throw new Failure(400);
        return PREFIX + id + "/" + operation;
    }

    private Map<String, Object> json(String method, String path, Map<String, ?> payload) throws IOException {
        byte[] bytes = payload == null ? null : JsonWriter.stringify(payload).getBytes(StandardCharsets.UTF_8);
        return request(method, path, bytes, "application/json; charset=utf-8");
    }

    private Map<String, Object> request(String method, String path, byte[] bytes, String contentType) throws IOException {
        try {
            return requestOnce(method, path, bytes, contentType);
        } catch (Failure error) {
            // Even on an authorization failure, never replay a key, create or kill request.
            if (!"GET".equals(method) || !staleCredentials(error.status)
                    || DevBridgeClient.refreshAndProve(context) != null) throw error;
            return requestOnce(method, path, bytes, contentType);
        }
    }

    private Map<String, Object> requestOnce(String method, String path, byte[] bytes, String contentType) throws IOException {
        HttpURLConnection connection = open(method, path, bytes, 6000);
        try {
            if (bytes != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", contentType);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
            }
            requireSuccess(connection);
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[2048];
                for (int count; (count = input.read(buffer)) != -1; ) {
                    if (output.size() + count > MAX_JSON) throw new Failure(502);
                    output.write(buffer, 0, count);
                }
                Object result = MiniJson.parse(output.toString(StandardCharsets.UTF_8.name()));
                if (!(result instanceof Map<?, ?>) || MiniJson.asObj(result).containsKey("error")) throw new Failure(502);
                return MiniJson.asObj(result);
            } catch (IllegalArgumentException invalid) {
                throw new Failure(502);
            }
        } finally {
            connection.disconnect();
        }
    }

    public InputStream stream(String id, StreamScope scope) throws IOException {
        String path = path(id, "stream");
        try {
            return streamOnce(path, scope);
        } catch (Failure error) {
            if (!scope.isOpen() || !staleCredentials(error.status)
                    || DevBridgeClient.refreshAndProve(context) != null) throw error;
            return streamOnce(path, scope);
        }
    }

    private InputStream streamOnce(String path, StreamScope scope) throws IOException {
        if (!scope.isOpen()) throw new Failure(410);
        HttpURLConnection connection = open("GET", path, null, 35000); // 25 s gateway keepalive
        connection.setRequestProperty("Accept", "text/event-stream");
        // Ask for identity explicitly: no transparent compression buffering on a long-lived feed.
        connection.setRequestProperty("Accept-Encoding", "identity");
        if (!scope.attach(connection)) {
            connection.disconnect();
            throw new Failure(410);
        }
        boolean keep = false;
        try {
            requireSuccess(connection);
            String type = connection.getContentType();
            if (type == null || !"text/event-stream".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
                throw new Failure(502);
            }
            InputStream input = connection.getInputStream();
            if (!scope.isOpen()) throw new Failure(410);
            keep = true;
            return new FilterInputStream(input) {
                @Override public void close() throws IOException {
                    scope.release(connection);
                    super.close();
                }
            };
        } finally {
            if (!keep) scope.release(connection);
        }
    }

    private HttpURLConnection open(String method, String path, byte[] bytes, int readTimeout) throws IOException {
        // Fresh proof before terminal traffic: stdin can carry passwords, not just ordinary keys.
        if (!NativeHostBridge.proveGateway(true) && DevBridgeClient.refreshAndProve(context) != null) {
            throw new Failure(503);
        }
        HttpURLConnection connection = NativeHostBridge.openGateway(method, path, bytes);
        connection.setConnectTimeout(2500);
        connection.setReadTimeout(readTimeout);
        connection.setUseCaches(false);
        // Errors are translated in the dev UI. Do not change the shared gateway's last UI language.
        return connection;
    }

    private static void requireSuccess(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status != 200) throw new Failure(status);
    }

    private static boolean staleCredentials(int status) { return status == 401 || status == 403; }

    /** One subscription per visible session; hiding/switching closes the socket off the UI thread. */
    public static final class StreamScope {
        private HttpURLConnection active;
        private boolean closed;

        public synchronized boolean isOpen() { return !closed; }

        private boolean attach(HttpURLConnection next) {
            HttpURLConnection previous;
            synchronized (this) {
                if (closed) return false;
                previous = active;
                active = next;
            }
            if (previous != null) previous.disconnect();
            return true;
        }

        private void release(HttpURLConnection connection) {
            synchronized (this) {
                if (active == connection) active = null;
            }
            connection.disconnect();
        }

        public void close() {
            HttpURLConnection connection;
            synchronized (this) {
                closed = true;
                connection = active;
                active = null;
            }
            if (connection != null) DISCONNECT.execute(connection::disconnect);
        }
    }
}
