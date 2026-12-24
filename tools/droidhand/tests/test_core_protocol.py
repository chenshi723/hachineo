# SPDX-License-Identifier: Apache-2.0
import json
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import unittest

try:
    import support
except ImportError:
    from tests import support

JAVA_DIR = support.JAVA_DIR


def _compile_probe(tmp: Path, probe_name: str, probe_src: str) -> tuple[str, str]:
    javac, java = shutil.which("javac"), shutil.which("java")
    if not javac or not java:
        raise unittest.SkipTest("JDK javac/java not available")
    cp, has_android = support.compile_jvm_probe(
        tmp, probe_name, probe_src, javac=javac, full_android=True
    )
    if not has_android:
        raise unittest.SkipTest("android.jar not available for CoreProtocol JVM probe")
    return java, cp


def _raw_http(port: int, payload: bytes, *, timeout: float = 3.0) -> bytes:
    with socket.create_connection(("127.0.0.1", port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        sock.sendall(payload)
        chunks = []
        while True:
            try:
                data = sock.recv(65536)
            except socket.timeout:
                break
            if not data:
                break
            chunks.append(data)
        return b"".join(chunks)


def _split_http(raw: bytes) -> tuple[int, dict[str, str], bytes]:
    head_bytes, _, body = raw.partition(b"\r\n\r\n")
    lines = head_bytes.decode("iso-8859-1").split("\r\n")
    status = int(lines[0].split(" ", 2)[1])
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    return status, headers, body


WIRE_FORMAT_PROBE = r"""
package com.local.droidhand;

import org.json.JSONObject;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

public final class WireFormatProbe {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        // ParsedTarget: path, +, %2B, fragment, first-key-wins, absolute URL
        WireFormat.ParsedTarget t1 = WireFormat.ParsedTarget.parse(
                "http://127.0.0.1:9999/slot/create?text=a+b%2Bc&dup=first&dup=second#frag");
        check("/slot/create".equals(t1.path()), "path=" + t1.path());
        check("a b+c".equals(t1.get("text")), "text=" + t1.get("text"));
        check("first".equals(t1.get("dup")), "first-key-wins=" + t1.get("dup"));
        check(t1.has("text") && !t1.has("missing"), "has");

        WireFormat.ParsedTarget empty = WireFormat.ParsedTarget.parse("");
        check("/".equals(empty.path()), "empty path");

        // ETag weak/strong/list/wildcard
        check(WireFormat.etagMatches("W/\"abc\"", "\"abc\""), "weak match");
        check(WireFormat.etagMatches("\"x\", \"abc\"", "\"abc\""), "list match");
        check(WireFormat.etagMatches("*", "\"abc\""), "wildcard match");
        check(!WireFormat.etagMatches("\"def\"", "\"abc\""), "mismatch");

        // Header sanitization & 304 no Content-Length
        String sanitized = WireFormat.sanitizeHeaderValue("image/png\r\nX-Inject: 1", "fallback");
        check(!sanitized.contains("\r") && !sanitized.contains("\n")
                && "image/pngX-Inject: 1".equals(sanitized), "strip crlf=" + sanitized);
        check("fallback".equals(WireFormat.sanitizeHeaderValue("\r\n\0 ", "fallback")), "fallback");
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("ETag", "\"s1\"");
        extra.put("\r\n", "ignored");
        String h304 = WireFormat.responseHead(304, null, -1L, extra, true);
        check(h304.startsWith("HTTP/1.1 304 Not Modified\r\n"), "304 head");
        check(!h304.contains("Content-Length:"), "304 omits content-length");
        check(h304.contains("ETag: \"s1\"\r\n"), "extra header");
        check(h304.contains("Connection: keep-alive\r\n"), "keep-alive");

        // Content-Length parsing
        check(WireFormat.parseContentLength(null, 1024) == 0, "null len");
        check(WireFormat.parseContentLength("42", 1024) == 42, "valid len");
        check(WireFormat.parseContentLength("-1", 1024) == -1, "neg len");
        check(WireFormat.parseContentLength("12a", 1024) == -1, "alpha len");
        check(WireFormat.parseContentLength("1025", 1024) == -2, "too big");
        check(WireFormat.parseContentLength("99999999999999999999999", 1024) == -2, "overflow");

        // JSON object parsing
        check(WireFormat.parseJsonObject(new byte[0]) != null, "empty json");
        check(WireFormat.parseJsonObject("{\"k\":1}".getBytes("UTF-8")).optInt("k", 0) == 1, "valid json");
        check(WireFormat.parseJsonObject("[1,2]".getBytes("UTF-8")) == null, "array rejected");
        check(WireFormat.parseJsonObject("{bad".getBytes("UTF-8")) == null, "malformed rejected");

        // Loopback guards
        Map<String, String> hdr = new HashMap<>();
        hdr.put("host", "127.0.0.1:8080");
        check(WireFormat.checkLoopbackGuards(hdr, 8080) == null, "valid host");
        check("invalid_host".equals(WireFormat.checkLoopbackGuards(hdr, 9090)), "wrong port");
        hdr.put("sec-fetch-mode", "cors");
        check("browser_request_forbidden".equals(WireFormat.checkLoopbackGuards(hdr, 8080)), "sec-fetch");

        // Body/query param precedence + raw null presence + invalid numbers
        JSONObject body = new JSONObject("{\"x\":12,\"flag\":\"yes\",\"text\":null}");
        WireFormat.ParsedTarget q = WireFormat.ParsedTarget.parse("/input?x=99&y=7.5&big=5000000000");
        check(WireFormat.intParam(body, q, "x", 0) == 12, "body wins over query");
        check(Math.abs(WireFormat.floatParam(body, q, "y", 0f) - 7.5f) < 1e-4f, "float from query");
        check(WireFormat.longParam(body, q, "big", 0L) == 5000000000L, "long > int");
        check(WireFormat.boolParam(body, q, "flag", false), "bool yes");
        check(WireFormat.hasRawParam(body, q, "text") && !WireFormat.hasParam(body, q, "text"), "raw null");
        boolean threw = false;
        try { WireFormat.intParam(body, q, "big", 0); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "int overflow throws");

        System.out.println("WIRE_FORMAT_OK");
    }
}
"""


CORE_LOOPBACK_SERVER = r"""
package com.local.droidhand;

import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class CoreLoopbackServer {
    public static void main(String[] args) throws Exception {
        final List<String> touched = Collections.synchronizedList(new ArrayList<String>());
        final List<String> shutdowns = Collections.synchronizedList(new ArrayList<String>());
        final List<String> events = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger activeSlots = new AtomicInteger(2);
        final String[] currentRoute = new String[]{""};
        final boolean[] running = new boolean[]{true};

        final ServerSocket server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        final int port = server.getLocalPort();
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2, 8, 5L, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(32));

        CoreProtocol.Handlers h = new CoreProtocol.Handlers() {
            @Override public int primaryDisplayId() { return 11; }
            @Override public int slotsCount() { return activeSlots.get(); }
            @Override public boolean hasActiveSlots() { return activeSlots.get() > 0; }
            @Override public String coreId() { return "core-test-1"; }
            @Override public void touchActivity() { touched.add(currentRoute[0]); }
            @Override public long idleRemainingSeconds() { return 120L; }

            @Override public JSONObject status(int requestedDisplayId) throws JSONException {
                currentRoute[0] = "/status";
                return Json.ok().put("display_id", requestedDisplayId >= 0 ? requestedDisplayId : 11)
                        .put("touched", String.join(",", touched))
                        .put("shutdowns", String.join(",", shutdowns))
                        .put("events", String.join(",", events));
            }

            @Override public boolean snapshot(CoreProtocol.Request req,
                                              CoreFrames.FrameResponseWriter writer,
                                              boolean keepAlive) throws Exception {
                currentRoute[0] = "/snapshot";
                String mode = req.param("mode");
                if ("304".equals(mode)) {
                    Map<String, String> hdr = new LinkedHashMap<>();
                    hdr.put("ETag", "\"seq-9\"");
                    return writer.sendNotModified(hdr, keepAlive);
                }
                if ("partial_throw".equals(mode)) {
                    writer.sendBytes(200, "image/png", "PNGDATA".getBytes("UTF-8"), null, false);
                    throw new IOException("late_stream_boom");
                }
                Map<String, String> hdr = new LinkedHashMap<>();
                hdr.put("X-DroidHand-Frame-Seq", "9");
                return writer.sendBytes(200, "image/png", new byte[]{1, 2, 3, 4}, hdr, keepAlive);
            }

            private JSONObject mark(String p) throws JSONException {
                currentRoute[0] = p;
                return Json.ok().put("route", p);
            }

            @Override public JSONObject waitSettle(CoreProtocol.Request r) throws Exception { return mark("/wait_settle"); }
            @Override public JSONObject launch(CoreProtocol.Request r) throws Exception { return mark("/launch"); }
            @Override public JSONObject startActivity(CoreProtocol.Request r) throws Exception { return mark("/start_activity"); }
            @Override public JSONObject input(CoreProtocol.Request r) throws Exception { return mark("/input"); }
            @Override public JSONObject clipboardGet() throws JSONException { return mark("/clipboard:GET").put("text", "ok"); }
            @Override public JSONObject clipboardSet(CoreProtocol.Request r) throws JSONException { return mark("/clipboard:POST").put("chars", r.param("text").length()); }
            @Override public JSONObject shortcuts(CoreProtocol.Request r) throws Exception { return mark("/shortcuts"); }
            @Override public JSONObject imeSwitch(CoreProtocol.Request r) throws Exception { return mark("/ime/switch"); }
            @Override public JSONObject imeRestore() throws Exception { return mark("/ime/restore"); }
            @Override public JSONObject imeStatus() throws JSONException { return mark("/ime/status"); }
            @Override public JSONObject slotsList() throws JSONException { return mark("/slots").put("slots_count", activeSlots.get()); }
            @Override public JSONObject slotCreate(CoreProtocol.Request r) throws Exception {
                int c = activeSlots.incrementAndGet();
                return mark("/slot/create").put("slots_count", c);
            }
            @Override public JSONObject slotDestroy(CoreProtocol.Request r) throws Exception {
                currentRoute[0] = "/slot/destroy";
                if (r.requestedDisplayId() == 999) {
                    return Json.error("display_not_found").put("display_id", 999);
                }
                int rem = Math.max(0, activeSlots.decrementAndGet());
                events.add("slot_destroy_rem_" + rem);
                return Json.ok().put("destroyed", true).put("remaining_slots", rem);
            }
            @Override public JSONObject slotIdle(CoreProtocol.Request r) throws Exception { return mark("/slot/idle"); }
            @Override public void requestShutdown(String reason) {
                shutdowns.add(reason);
                events.add("shutdown:" + reason);
            }
            @Override public void reportError(Throwable t) {
                events.add("err:" + t.getClass().getSimpleName());
            }
        };

        // Track actual route in touchActivity by wrapping a dedicated counter per request
        final List<String> touchLog = Collections.synchronizedList(new ArrayList<String>());
        final CoreProtocol.Handlers wrapped = new CoreProtocol.Handlers() {
            @Override public int primaryDisplayId() { return h.primaryDisplayId(); }
            @Override public int slotsCount() { return h.slotsCount(); }
            @Override public boolean hasActiveSlots() { return h.hasActiveSlots(); }
            @Override public String coreId() { return h.coreId(); }
            @Override public void touchActivity() { touchLog.add("T"); }
            @Override public long idleRemainingSeconds() { return h.idleRemainingSeconds(); }
            @Override public JSONObject status(int d) throws JSONException {
                return h.status(d).put("touch_count", touchLog.size());
            }
            @Override public boolean snapshot(CoreProtocol.Request req, CoreFrames.FrameResponseWriter w, boolean ka) throws Exception { return h.snapshot(req, w, ka); }
            @Override public JSONObject waitSettle(CoreProtocol.Request r) throws Exception { return h.waitSettle(r); }
            @Override public JSONObject launch(CoreProtocol.Request r) throws Exception { return h.launch(r); }
            @Override public JSONObject startActivity(CoreProtocol.Request r) throws Exception { return h.startActivity(r); }
            @Override public JSONObject input(CoreProtocol.Request r) throws Exception { return h.input(r); }
            @Override public JSONObject clipboardGet() throws JSONException { return h.clipboardGet(); }
            @Override public JSONObject clipboardSet(CoreProtocol.Request r) throws JSONException { return h.clipboardSet(r); }
            @Override public JSONObject shortcuts(CoreProtocol.Request r) throws Exception { return h.shortcuts(r); }
            @Override public JSONObject imeSwitch(CoreProtocol.Request r) throws Exception { return h.imeSwitch(r); }
            @Override public JSONObject imeRestore() throws Exception { return h.imeRestore(); }
            @Override public JSONObject imeStatus() throws JSONException { return h.imeStatus(); }
            @Override public JSONObject slotsList() throws JSONException { return h.slotsList(); }
            @Override public JSONObject slotCreate(CoreProtocol.Request r) throws Exception { return h.slotCreate(r); }
            @Override public JSONObject slotDestroy(CoreProtocol.Request r) throws Exception { return h.slotDestroy(r); }
            @Override public JSONObject slotIdle(CoreProtocol.Request r) throws Exception { return h.slotIdle(r); }
            @Override public void requestShutdown(String reason) { h.requestShutdown(reason); }
            @Override public void reportError(Throwable t) { h.reportError(t); }
        };

        final CoreProtocol proto = new CoreProtocol(
                "vscore-secret",
                () -> port,
                () -> running[0],
                pool,
                wrapped,
                () -> System.nanoTime() / 1_000_000L,
                220L, 220L, 2000L, 180L);

        System.out.println("PORT=" + port);
        System.out.flush();

        while (running[0]) {
            Socket client = server.accept();
            pool.execute(() -> proto.handle(client));
        }
    }
}
"""


class CoreProtocolTests(unittest.TestCase):
    def test_core_protocol_boundary_and_single_exit_writer(self):
        vs_src = (JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")
        proto_src = (JAVA_DIR / "CoreProtocol.java").read_text(encoding="utf-8")
        wire_src = (JAVA_DIR / "WireFormat.java").read_text(encoding="utf-8")
        http_src = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")

        # VsCore stays the app_process entrypoint and sole process-exit writer
        self.assertIn("public static void main(String[] args)", vs_src)
        self.assertIn("scheduleShutdown(", vs_src)
        self.assertIn("System.exit(", vs_src)
        for moved in (
            "private static void handle(Socket",
            "private static boolean route(",
            "requiredMethod(String path)",
            "statusForResponse(JSONObject",
            "responseHead(",
            "class LineTooLongException",
        ):
            self.assertNotIn(moved, vs_src, f"VsCore still contains extracted protocol piece: {moved}")

        # CoreProtocol and WireFormat never exit the process or couple to App services
        for name, src in (("CoreProtocol", proto_src), ("WireFormat", wire_src)):
            self.assertNotIn("System.exit(", src, f"{name} must not call System.exit")
            self.assertNotIn("HttpServer", src, f"{name} must not reference HttpServer")
            self.assertNotIn("DroidAccessibilityService", src, f"{name} must not reference A11y service")

        # WireFormat is strictly stateless pure wire encoding with zero Android or Core coupling
        self.assertNotIn("import android.", wire_src)
        self.assertNotIn("VsCore", wire_src)
        self.assertNotIn("CoreProtocol", wire_src)

        # HttpServer delegates pure wire encoding to WireFormat without duplicating it
        self.assertIn("WireFormat.sendJson(", http_src)
        self.assertIn("WireFormat.readLine(", http_src)
        self.assertIn("WireFormat.responseHead(", http_src)
        self.assertNotIn("private static String responseHead(", http_src)
        self.assertNotIn("private static String reason(", http_src)
        self.assertNotIn("private static String readLine(", http_src)

        # Historical self-talk comments removed from CoreProtocol and VsCore
        self.assertNotIn("Wait: requiredMethod returns single method string", proto_src)
        self.assertNotIn("Wait: requiredMethod returns single method string", vs_src)

    def test_wire_format_parsing_and_encoding_jvm_runtime(self):
        with tempfile.TemporaryDirectory() as td:
            java, cp = _compile_probe(Path(td), "WireFormatProbe", WIRE_FORMAT_PROBE)
            run = subprocess.run(
                [java, "-cp", cp, "com.local.droidhand.WireFormatProbe"],
                capture_output=True, text=True, timeout=30,
            )
            self.assertEqual(run.returncode, 0, f"stderr={run.stderr}\nstdout={run.stdout}")
            self.assertIn("WIRE_FORMAT_OK", run.stdout)

    def test_core_protocol_live_loopback_routes_idle_and_orderly_exit(self):
        with tempfile.TemporaryDirectory() as td:
            java, cp = _compile_probe(Path(td), "CoreLoopbackServer", CORE_LOOPBACK_SERVER)
            proc = subprocess.Popen(
                [java, "-cp", cp, "com.local.droidhand.CoreLoopbackServer"],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            )
            try:
                assert proc.stdout is not None
                line = proc.stdout.readline().strip()
                self.assertTrue(line.startswith("PORT="), f"server failed to start: {line}")
                port = int(line.split("=", 1)[1])
                self._verify_guards_and_auth(port)
                self._verify_19_pairs_and_idle_non_renewal(port)
                self._verify_keepalive_streams_timeouts_and_orderly_exit(port)
            finally:
                proc.terminate()
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=3)
                if proc.stdout is not None:
                    proc.stdout.close()
                if proc.stderr is not None:
                    proc.stderr.close()

    def _verify_guards_and_auth(self, port: int):
        host = f"Host: 127.0.0.1:{port}\r\n"
        tok = "X-DroidHand-Vscreen: vscore-secret\r\n"
        close = "Connection: close\r\n\r\n"

        # GET /ping is the ONLY public route
        code, _, body = _split_http(_raw_http(port, f"GET /ping HTTP/1.1\r\n{host}{close}".encode()))
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body)["service"], "droidhand-vscreen")

        for req_line in ("POST /ping", "GET /status", "GET /nonexistent"):
            code, _, body = _split_http(_raw_http(port, f"{req_line} HTTP/1.1\r\n{host}{close}".encode()))
            self.assertEqual((code, json.loads(body)["error"]), (401, "unauthorized"), req_line)

        # Security guards: Origin, Referer, Sec-Fetch, missing/bad Host, Transfer-Encoding, dup header
        cases = [
            (f"GET /ping HTTP/1.1\r\n{host}Origin: https://x.test\r\n{close}", 403, "origin_forbidden"),
            (f"GET /ping HTTP/1.1\r\n{host}Referer: https://x.test\r\n{close}", 403, "browser_request_forbidden"),
            (f"GET /ping HTTP/1.1\r\n{host}Sec-Fetch-Site: cross-site\r\n{close}", 403, "browser_request_forbidden"),
            (f"GET /ping HTTP/1.1\r\n{close}", 400, "missing_host"),
            (f"GET /ping HTTP/1.1\r\nHost: evil.example\r\n{close}", 403, "invalid_host"),
            (f"POST /touch HTTP/1.1\r\n{host}{tok}Transfer-Encoding: chunked\r\n{close}", 501, "transfer_encoding_unsupported"),
            (f"GET /ping HTTP/1.1\r\n{host}{host}{close}", 400, "duplicate_header"),
            (f"GET /{'a' * 17000} HTTP/1.1\r\n{host}{close}", 400, "bad_request"),
            (f"GET /ping HTTP/1.1\r\n{host}X-Long: {'b' * 17000}\r\n{close}", 431, "headers_too_large"),
            (f"POST /touch HTTP/1.1\r\n{host}{tok}Content-Length: nope\r\n{close}", 400, "invalid_content_length"),
            (f"POST /touch HTTP/1.1\r\n{host}{tok}Content-Length: 1048577\r\n{close}", 413, "body_too_large"),
            (f"POST /touch HTTP/1.1\r\n{host}{tok}Content-Length: 5\r\n{close}[1,2]", 400, "invalid_json"),
        ]
        for raw, exp_code, exp_err in cases:
            code, _, body = _split_http(_raw_http(port, raw.encode()))
            self.assertEqual((code, json.loads(body)["error"]), (exp_code, exp_err))

        # Method & 404 checks
        code, _, body = _split_http(_raw_http(port, f"GET /unknown HTTP/1.1\r\n{host}{tok}{close}".encode()))
        self.assertEqual((code, json.loads(body)["error"]), (404, "not_found"))
        code, _, body = _split_http(_raw_http(port, f"PUT /clipboard HTTP/1.1\r\n{host}{tok}{close}".encode()))
        self.assertEqual((code, json.loads(body)["allowed"]), (405, "GET, POST"))
        code, _, body = _split_http(_raw_http(port, f"POST /status HTTP/1.1\r\n{host}{tok}{close}".encode()))
        self.assertEqual((code, json.loads(body)["allowed"]), (405, "GET"))
        code, _, body = _split_http(_raw_http(port, f"GET /input HTTP/1.1\r\n{host}{tok}{close}".encode()))
        self.assertEqual((code, json.loads(body)["allowed"]), (405, "POST"))

    def _verify_19_pairs_and_idle_non_renewal(self, port: int):
        hdr = f"Host: 127.0.0.1:{port}\r\nX-DroidHand-Vscreen: vscore-secret\r\nConnection: close\r\n\r\n"

        def touch_count() -> int:
            code, _, body = _split_http(_raw_http(port, f"GET /status HTTP/1.1\r\n{hdr}".encode()))
            self.assertEqual(code, 200)
            return int(json.loads(body)["touch_count"])

        # Status endpoints MUST NOT renew idle timer
        before = touch_count()
        for path in ("/ping", "/status", "/ime/status", "/slots"):
            code, _, _ = _split_http(_raw_http(port, f"GET {path} HTTP/1.1\r\n{hdr}".encode()))
            self.assertEqual(code, 200, path)
        self.assertEqual(touch_count(), before, "status queries must never call touchActivity()")

        # All other non-destroy 14 method-path pairs MUST renew idle timer
        renewing = [
            ("GET", "/snapshot"),
            ("GET", "/wait_settle"),
            ("GET", "/shortcuts"),
            ("GET", "/clipboard"),
            ("POST", "/clipboard"),
            ("POST", "/touch"),
            ("POST", "/launch"),
            ("POST", "/start_activity"),
            ("POST", "/input"),
            ("POST", "/ime/switch"),
            ("POST", "/ime/restore"),
            ("POST", "/slot/create"),
            ("POST", "/slot/idle"),
        ]
        for method, path in renewing:
            prev = touch_count()
            code, _, _ = _split_http(_raw_http(port, f"{method} {path} HTTP/1.1\r\n{hdr}".encode()))
            self.assertEqual(code, 200, f"{method} {path}")
            self.assertEqual(touch_count(), prev + 1, f"{method} {path} must renew idle timer")

    def _verify_keepalive_streams_timeouts_and_orderly_exit(self, port: int):
        hdr_ka = f"Host: 127.0.0.1:{port}\r\nX-DroidHand-Vscreen: vscore-secret\r\nConnection: keep-alive\r\n\r\n"
        hdr_close = f"Host: 127.0.0.1:{port}\r\nX-DroidHand-Vscreen: vscore-secret\r\nConnection: close\r\n\r\n"

        # 304 Not Modified preserves Keep-Alive + follow-up request on same socket + silent idle close
        with socket.create_connection(("127.0.0.1", port), timeout=3.0) as sock:
            sock.settimeout(2.0)
            sock.sendall(f"GET /snapshot?mode=304 HTTP/1.1\r\n{hdr_ka}".encode())
            r1 = sock.recv(4096).decode("iso-8859-1")
            self.assertTrue(r1.startswith("HTTP/1.1 304 Not Modified\r\n"))
            self.assertIn("Connection: keep-alive", r1)
            sock.sendall(f"GET /ping HTTP/1.1\r\n{hdr_ka}".encode())
            r2 = sock.recv(4096).decode("iso-8859-1")
            self.assertTrue(r2.startswith("HTTP/1.1 200 OK\r\n"))
            # Wait for Keep-Alive idle close: must close cleanly with NO 408
            tail = sock.recv(4096)
            self.assertEqual(tail, b"")

        # Partial stream throw: single commit (no trailing 500 response)
        raw_half = _raw_http(port, f"GET /snapshot?mode=partial_throw HTTP/1.1\r\n{hdr_close}".encode())
        self.assertEqual(raw_half.count(b"HTTP/1.1 "), 1)
        self.assertTrue(raw_half.startswith(b"HTTP/1.1 200 OK") and raw_half.endswith(b"PNGDATA"))

        # InvalidParameterException -> single 400 with detail
        raw_bad = _raw_http(port, f"GET /status?display_id=abc HTTP/1.1\r\n{hdr_close}".encode())
        code, _, body = _split_http(raw_bad)
        self.assertEqual((code, raw_bad.count(b"HTTP/1.1 "), json.loads(body)["error"]), (400, 1, "invalid_parameter"))

        # First-request header timeout (incomplete headers, no trailing CRLF) -> single 408
        raw_408 = _raw_http(port, f"GET /ping HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n".encode())
        code, _, body = _split_http(raw_408)
        self.assertEqual((code, raw_408.count(b"HTTP/1.1 "), json.loads(body)["error"]), (408, 1, "request_timeout"))

        # Non-last /slot/destroy keeps connection alive and does NOT request shutdown (activeSlots currently 3 -> 2 -> 1)
        with socket.create_connection(("127.0.0.1", port), timeout=3.0) as sock:
            sock.settimeout(2.0)
            sock.sendall(f"POST /slot/destroy HTTP/1.1\r\n{hdr_ka}".encode())
            c1, h1, b1 = _split_http(sock.recv(4096))
            self.assertEqual((c1, h1.get("connection"), json.loads(b1)["remaining_slots"]), (200, "keep-alive", 2))
            sock.sendall(f"POST /slot/destroy HTTP/1.1\r\n{hdr_ka}".encode())
            c2, h2, b2 = _split_http(sock.recv(4096))
            self.assertEqual((c2, h2.get("connection"), json.loads(b2)["remaining_slots"]), (200, "keep-alive", 1))

        # Non-existent slot destroy returns 404 display_not_found without triggering shutdown
        c404, _, b404 = _split_http(_raw_http(port, f"POST /slot/destroy?display_id=999 HTTP/1.1\r\n{hdr_close}".encode()))
        self.assertEqual((c404, json.loads(b404)["error"]), (404, "display_not_found"))

        # Verify zero shutdowns so far
        _, _, st_before = _split_http(_raw_http(port, f"GET /status HTTP/1.1\r\n{hdr_close}".encode()))
        self.assertEqual(json.loads(st_before)["shutdowns"], "")

        # Destroying LAST slot returns 200 + Connection: close, closes socket cleanly, THEN requests shutdown
        raw_last = _raw_http(port, f"POST /slot/destroy HTTP/1.1\r\n{hdr_ka}".encode())
        clast, hlast, blast = _split_http(raw_last)
        self.assertEqual((clast, hlast.get("connection"), json.loads(blast)["remaining_slots"]), (200, "close", 0))

        # POST /destroy returns 200 + Connection: close, closes socket cleanly, THEN requests shutdown
        raw_dest = _raw_http(port, f"POST /destroy HTTP/1.1\r\n{hdr_ka}".encode())
        cdest, hdest, bdest = _split_http(raw_dest)
        self.assertEqual((cdest, hdest.get("connection"), json.loads(bdest)["destroyed"]), (200, "close", True))

        _, _, st_after = _split_http(_raw_http(port, f"GET /status HTTP/1.1\r\n{hdr_close}".encode()))
        self.assertEqual(json.loads(st_after)["shutdowns"], "last_slot_destroyed,destroy_requested")


if __name__ == "__main__":
    unittest.main()
