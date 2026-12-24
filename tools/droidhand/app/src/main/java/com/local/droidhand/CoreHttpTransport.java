package com.local.droidhand;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure JDK 8 loopback HTTP/1.1 Keep-Alive transport for VsCore.
 *
 * <p>Enforces the unified DroidHand retry budget:
 * <ul>
 *   <li>Only read-only ({@code GET}) requests on a reused keep-alive socket may retry once
 *       before response headers start (and never on timeout).</li>
 *   <li>Writes with unknown outcome after TCP connect never retry and return a structured
 *       {@link Response#outcomeUnknown(String)} marker.</li>
 *   <li>Half-streamed buffered responses return {@link Response#incompleteRead()} on reads or
 *       {@link Response#outcomeUnknown(String)} with {@code incomplete_response} on writes;
 *       committed zero-copy streams rethrow {@link IOException} without retrying.</li>
 * </ul>
 */
final class CoreHttpTransport {

    static final String HEADER = "X-DroidHand-Vscreen";
    static final int MAX_RESPONSE = 32 * 1024 * 1024;
    static final int MAX_POOL_SIZE = 4;
    static final long POOL_IDLE_TTL_MS = 1800L;
    private static final long POOL_IDLE_TTL_NANOS = POOL_IDLE_TTL_MS * 1_000_000L;
    static final int POOL_MAX_USES = 95;

    private static final Object POOL_LOCK = new Object();
    private static final Deque<PooledConnection> POOL = new ArrayDeque<>();

    private CoreHttpTransport() {
    }

    enum Phase {
        CONNECTING,
        WRITTEN,
        RESPONSE_STARTED,
        STREAM_COMMITTED
    }

    interface StreamConsumer {
        /**
         * Called when HTTP response headers are received. Return a non-null {@link OutputStream}
         * to commit zero-copy streaming; return {@code null} to buffer into {@link Response#body}.
         */
        OutputStream onHeaders(int code, String contentType, long contentLength,
                               Map<String, String> headers) throws IOException;
    }

    static final class Response {
        final int code;
        final String contentType;
        final byte[] body;
        final Map<String, String> headers;
        final boolean outcomeUnknown;
        final boolean incompleteRead;
        final String failureCause;

        Response(int code, String contentType, byte[] body, Map<String, String> headers,
                 boolean outcomeUnknown, boolean incompleteRead, String failureCause) {
            this.code = code;
            this.contentType = contentType == null ? "" : contentType;
            this.body = body == null ? new byte[0] : body;
            this.headers = headers == null
                    ? Collections.<String, String>emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            this.outcomeUnknown = outcomeUnknown;
            this.incompleteRead = incompleteRead;
            this.failureCause = failureCause == null ? "" : failureCause;
        }

        static Response ok(int code, String contentType, byte[] body, Map<String, String> headers) {
            return new Response(code, contentType, body, headers, false, false, "");
        }

        static Response outcomeUnknown(String cause) {
            String normalized = (cause == null || cause.isEmpty()) ? "core_response_lost" : cause;
            return new Response(0, "", new byte[0], Collections.<String, String>emptyMap(),
                    true, false, normalized);
        }

        static Response incompleteRead() {
            return new Response(0, "", new byte[0], Collections.<String, String>emptyMap(),
                    false, true, "incomplete_response");
        }

        String header(String name) {
            if (name == null) {
                return null;
            }
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private static final class PooledConnection {
        final int port;
        final Socket socket;
        final BufferedInputStream in;
        final OutputStream out;
        int uses;
        long lastUsedNanos;

        PooledConnection(int port, Socket socket) throws IOException {
            this.port = port;
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream(), 8192);
            this.out = socket.getOutputStream();
            this.lastUsedNanos = System.nanoTime();
        }

        void closeQuietly() {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Core retryability classification aligned with protocol-v3.json: only GET is read-only. */
    static boolean isReadOnly(String method, String path) {
        return method != null && "GET".equalsIgnoreCase(method.trim());
    }

    static void closeAllPooledConnections() {
        synchronized (POOL_LOCK) {
            while (!POOL.isEmpty()) {
                POOL.removeFirst().closeQuietly();
            }
        }
    }

    static Response execute(int port, String token, String method, String path,
                            Map<String, String> extraHeaders, byte[] payload,
                            StreamConsumer consumer, int timeoutMs) throws IOException {
        byte[] fullRequest = buildRequestBytes(port, token, method, path, extraHeaders, payload);
        boolean readOnly = isReadOnly(method, path);
        int maxAttempts = readOnly ? 2 : 1;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            PooledConnection conn = null;
            boolean[] reusedRef = new boolean[]{false};
            boolean keepConn = false;
            Phase phase = Phase.CONNECTING;
            boolean responseStarted = false;
            boolean streamCommitted = false;
            try {
                conn = checkoutConnection(port, timeoutMs, reusedRef);
                boolean reused = reusedRef[0];
                phase = Phase.WRITTEN;
                conn.out.write(fullRequest);
                conn.out.flush();

                String statusLine = readAsciiLine(conn.in);
                if (statusLine == null) {
                    conn.closeQuietly();
                    conn = null;
                    if (readOnly && reused && attempt == 0 && !responseStarted && !streamCommitted) {
                        continue;
                    }
                    return readOnly ? null : Response.outcomeUnknown("core_response_lost");
                }
                int code = parseStatusCode(statusLine);
                if (code <= 0) {
                    conn.closeQuietly();
                    conn = null;
                    return readOnly ? null : Response.outcomeUnknown("core_response_lost");
                }
                phase = Phase.RESPONSE_STARTED;
                responseStarted = true;

                Map<String, String> respHeaders = readHeaders(conn.in);
                String contentType = respHeaders.get("content-type");
                long contentLength = parseContentLength(respHeaders.get("content-length"));
                boolean serverClose = "close".equalsIgnoreCase(respHeaders.get("connection"));
                conn.uses++;

                if (code == 304 || code == 204) {
                    if (consumer != null) {
                        consumer.onHeaders(code, contentType, 0L, respHeaders);
                    }
                    keepConn = !serverClose;
                    if (keepConn) {
                        returnConnection(conn);
                        conn = null;
                    }
                    return Response.ok(code, contentType, new byte[0], respHeaders);
                }

                if (consumer != null) {
                    OutputStream forwardOut = consumer.onHeaders(
                            code, contentType, contentLength, respHeaders);
                    if (forwardOut != null) {
                        phase = Phase.STREAM_COMMITTED;
                        streamCommitted = true;
                        boolean streamedOk = streamExact(conn.in, forwardOut, contentLength);
                        forwardOut.flush();
                        if (contentLength >= 0L && !streamedOk) {
                            throw new IOException("incomplete_stream");
                        }
                        keepConn = streamedOk && contentLength >= 0L && !serverClose;
                        if (keepConn) {
                            returnConnection(conn);
                            conn = null;
                        }
                        return Response.ok(code, contentType, new byte[0], respHeaders);
                    }
                }

                byte[] bytes;
                boolean readComplete;
                if (contentLength >= 0L) {
                    int cap = (int) Math.min(contentLength, MAX_RESPONSE);
                    bytes = readExact(conn.in, cap);
                    readComplete = bytes.length == cap && contentLength <= MAX_RESPONSE;
                } else {
                    bytes = readAll(conn.in);
                    readComplete = false;
                }
                keepConn = readComplete && !serverClose;
                if (keepConn) {
                    returnConnection(conn);
                    conn = null;
                }
                return Response.ok(code, contentType, bytes, respHeaders);
            } catch (IOException ioe) {
                if (conn != null) {
                    conn.closeQuietly();
                    conn = null;
                }
                boolean reused = reusedRef[0];
                if (readOnly && reused && attempt == 0 && !responseStarted && !streamCommitted
                        && !(ioe instanceof SocketTimeoutException)) {
                    continue;
                }
                if (streamCommitted) {
                    throw ioe;
                }
                return classifyIoFailure(readOnly, phase, responseStarted, ioe);
            } catch (Throwable t) {
                if (conn != null) {
                    conn.closeQuietly();
                    conn = null;
                }
                if (streamCommitted) {
                    throw new IOException("stream_failed", t);
                }
                if (!readOnly && phase != Phase.CONNECTING) {
                    return Response.outcomeUnknown(
                            responseStarted ? "incomplete_response" : "core_response_lost");
                }
                return null;
            } finally {
                if (conn != null && !keepConn) {
                    conn.closeQuietly();
                }
            }
        }
        return null;
    }

    private static Response classifyIoFailure(boolean readOnly, Phase phase,
                                              boolean responseStarted, IOException ioe) {
        if (phase == Phase.CONNECTING || ioe instanceof ConnectException) {
            return null;
        }
        if (!readOnly) {
            if (ioe instanceof SocketTimeoutException) {
                return Response.outcomeUnknown("core_timeout");
            }
            return Response.outcomeUnknown(
                    responseStarted ? "incomplete_response" : "core_response_lost");
        }
        if (responseStarted && !(ioe instanceof SocketTimeoutException)) {
            return Response.incompleteRead();
        }
        return null;
    }

    private static byte[] buildRequestBytes(int port, String token, String method, String path,
                                            Map<String, String> extraHeaders, byte[] payload) {
        StringBuilder reqHead = new StringBuilder(256);
        reqHead.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        reqHead.append("Host: 127.0.0.1:").append(port).append("\r\n");
        reqHead.append(HEADER).append(": ").append(token == null ? "" : token).append("\r\n");
        reqHead.append("Connection: keep-alive\r\n");
        reqHead.append("Accept: application/json, image/*\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    reqHead.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
        }
        if (payload != null) {
            reqHead.append("Content-Type: application/json; charset=utf-8\r\n");
            reqHead.append("Content-Length: ").append(payload.length).append("\r\n");
        }
        reqHead.append("\r\n");
        byte[] headBytes = reqHead.toString().getBytes(StandardCharsets.ISO_8859_1);
        if (payload == null) {
            return headBytes;
        }
        byte[] full = new byte[headBytes.length + payload.length];
        System.arraycopy(headBytes, 0, full, 0, headBytes.length);
        System.arraycopy(payload, 0, full, headBytes.length, payload.length);
        return full;
    }

    private static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> respHeaders = new LinkedHashMap<>();
        while (true) {
            String line = readAsciiLine(in);
            if (line == null) {
                throw new EOFException("unexpected_eof_in_headers");
            }
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String v = line.substring(colon + 1).trim();
                respHeaders.put(k, v);
            }
        }
        return respHeaders;
    }

    private static long parseContentLength(String lenStr) {
        if (lenStr == null || lenStr.isEmpty()) {
            return -1L;
        }
        try {
            return Long.parseLong(lenStr);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static PooledConnection checkoutConnection(int port, int timeoutMs, boolean[] reusedOut)
            throws IOException {
        long nowNanos = System.nanoTime();
        synchronized (POOL_LOCK) {
            while (!POOL.isEmpty()) {
                PooledConnection candidate = POOL.removeFirst();
                if (candidate.port != port
                        || candidate.socket.isClosed()
                        || !candidate.socket.isConnected()
                        || candidate.uses >= POOL_MAX_USES
                        || (nowNanos - candidate.lastUsedNanos) > POOL_IDLE_TTL_NANOS) {
                    candidate.closeQuietly();
                    continue;
                }
                try {
                    candidate.socket.setSoTimeout(timeoutMs);
                    reusedOut[0] = true;
                    return candidate;
                } catch (Throwable t) {
                    candidate.closeQuietly();
                }
            }
        }
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress("127.0.0.1", port), Math.min(timeoutMs, 3000));
            socket.setSoTimeout(timeoutMs);
            reusedOut[0] = false;
            return new PooledConnection(port, socket);
        } catch (IOException e) {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
            throw e;
        }
    }

    private static void returnConnection(PooledConnection conn) {
        if (conn == null) {
            return;
        }
        synchronized (POOL_LOCK) {
            if (!conn.socket.isClosed() && conn.uses < POOL_MAX_USES && POOL.size() < MAX_POOL_SIZE) {
                conn.lastUsedNanos = System.nanoTime();
                POOL.addFirst(conn);
                return;
            }
        }
        conn.closeQuietly();
    }

    static int parseStatusCode(String statusLine) {
        String[] parts = statusLine.trim().split("\\s+", 3);
        if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
            return -1;
        }
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buf.write(b);
            }
            if (buf.size() > 16 * 1024) {
                throw new IOException("header_line_too_long");
            }
        }
        if (b == -1 && buf.size() == 0) {
            return null;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    static boolean streamExact(InputStream in, OutputStream out, long expected)
            throws IOException {
        byte[] buffer = new byte[16384];
        if (expected < 0L) {
            int n;
            long total = 0L;
            while (total < MAX_RESPONSE && (n = in.read(buffer)) >= 0) {
                int toWrite = (int) Math.min(n, MAX_RESPONSE - total);
                out.write(buffer, 0, toWrite);
                total += toWrite;
            }
            return false;
        }
        if (expected > MAX_RESPONSE) {
            throw new IOException("stream_too_large");
        }
        long remaining = expected;
        while (remaining > 0L) {
            int toRead = (int) Math.min(buffer.length, remaining);
            int n = in.read(buffer, 0, toRead);
            if (n < 0) {
                throw new EOFException("unexpected_eof");
            }
            out.write(buffer, 0, n);
            remaining -= n;
        }
        return true;
    }

    static byte[] readExact(InputStream in, int expected) throws IOException {
        if (expected <= 0) {
            return new byte[0];
        }
        byte[] out = new byte[expected];
        int offset = 0;
        while (offset < expected) {
            int n = in.read(out, offset, expected - offset);
            if (n < 0) {
                throw new EOFException("unexpected_eof");
            }
            offset += n;
        }
        return out;
    }

    static byte[] readAll(InputStream in) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) >= 0) {
            if (out.size() >= MAX_RESPONSE) {
                break;
            }
            out.write(buffer, 0, Math.min(n, MAX_RESPONSE - out.size()));
        }
        return out.toByteArray();
    }
}
