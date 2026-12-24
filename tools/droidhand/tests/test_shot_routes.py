"""R-133 ShotRoutes lifecycle tests: long-lived locks, ETag/304, SoM/crop, JSON vs stream."""

from __future__ import annotations

import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import support


_BASE64_SHIM = """package android.util;
public final class Base64 {
    public static final int NO_WRAP = 2;
    public static String encodeToString(byte[] input, int flags) {
        return java.util.Base64.getEncoder().encodeToString(input);
    }
}
"""

_SHOT_PROBE_JAVA = r"""package com.local.droidhand;

import android.content.Context;
import android.graphics.Rect;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class ShotRoutesProbe {
    private static void eq(Object a, Object b, String m) {
        if (a == null ? b != null : !a.equals(b)) throw new AssertionError(m + ": " + a + " != " + b);
    }
    private static void check(boolean cond, String m) { if (!cond) throw new AssertionError(m); }

    private static final class RecordingWriter implements BridgeRoutes.ResponseWriter {
        int code = -1;
        String contentType;
        byte[] body;
        JSONObject json;
        Map<String, String> headers;
        boolean notModified;
        final boolean[] committed = new boolean[]{false};
        final ByteArrayOutputStream rawStream = new ByteArrayOutputStream();
        int writes = 0;

        @Override public boolean isKeepAlive() { return true; }
        @Override public boolean isCommitted() { return committed[0]; }
        @Override public boolean[] committedFlag() { return committed; }
        @Override public boolean sendJson(int c, JSONObject o) {
            return sendJson(c, o, true);
        }
        @Override public boolean sendJson(int c, JSONObject o, boolean ka) {
            writes++; committed[0] = true; code = c; json = o; return ka && c < 400;
        }
        @Override public boolean sendBytes(int c, String ct, byte[] b, Map<String, String> h) {
            writes++; committed[0] = true; code = c; contentType = ct; body = b; headers = h; return c < 400;
        }
        @Override public boolean sendNotModified(Map<String, String> h) {
            writes++; committed[0] = true; code = 304; notModified = true; headers = h; return true;
        }
        @Override public OutputStream beginRawStream(
                int c, String ct, long len, Map<String, String> h, boolean ka) {
            writes++; committed[0] = true; code = c; contentType = ct; headers = h; return rawStream;
        }
    }

    private static BridgeRoutes.Request shotReq(String qs, Map<String, String> hdrs) {
        return new BridgeRoutes.Request("GET", "/screen/shot",
                BridgeParams.Query.parse("/screen/shot?" + qs), hdrs, new JSONObject());
    }

    public static void main(String[] args) throws Exception {
        verifyHelpers();
        verifyDeliverAndSemaphores();
        runLiveHttpServer();
    }

    private static void verifyHelpers() throws Exception {
        // ETag / stripTag
        check(BridgeParams.etagMatches("W/\"abc\"", "\"abc\""), "weak etag");
        check(BridgeParams.etagMatches("\"x\", \"abc\"", "\"abc\""), "multi etag");
        check(BridgeParams.etagMatches("*", "\"abc\""), "wildcard etag");
        check(!BridgeParams.etagMatches("\"other\"", "\"abc\""), "mismatch etag");
        eq(BridgeParams.stripTag(" W/\"tag-1\" "), "tag-1", "stripTag");

        // Crop rect pixel + norm + invalid
        Rect px = ShotRoutes.parseCropRect("10, 20, 300, 400", false, 1080, 2400);
        eq(px.left + "," + px.top + "," + px.right + "," + px.bottom, "10,20,300,400", "px crop");
        Rect nm = ShotRoutes.parseCropRect("100,200,500,600", true, 1000, 2000);
        eq(nm.left + "," + nm.top + "," + nm.right + "," + nm.bottom, "100,400,500,1200", "norm crop");
        for (String bad : new String[]{"10,20,30", "a,b,c,d", "-1,0,10,10", "50,50,50,100"}) {
            boolean threw = false;
            try { ShotRoutes.parseCropRect(bad, false, 100, 100); }
            catch (BridgeParams.InvalidParameterException e) { eq(e.parameter, "crop", "bad crop param"); threw = true; }
            check(threw, "crop must throw for " + bad);
        }
        boolean normOut = false;
        try { ShotRoutes.parseCropRect("0,0,1001,100", true, 1000, 1000); }
        catch (BridgeParams.InvalidParameterException e) { normOut = true; }
        check(normOut, "norm crop >1000");

        // Header forwarding + CRLF strip
        Map<String, String> rawH = new LinkedHashMap<>();
        rawH.put("x-droidhand-width", "540\r\nEvil: 1");
        rawH.put("x-frame-seq", "42");
        rawH.put("etag", "\"v-42\"");
        rawH.put("ignored", "nope");
        Map<String, String> fwd = ShotRoutes.extractForwardedShotHeaders(rawH);
        eq(fwd.get("X-DroidHand-Width"), "540Evil: 1", "sanitized width");
        eq(fwd.get("X-Frame-Seq"), "42", "frame seq");
        eq(fwd.get("ETag"), "\"v-42\"", "etag forwarded");
        check(!fwd.containsKey("ignored"), "unknown header dropped");

        // buildSomBoxes: empty tree -> empty list; cropped tree -> intersected & scaled
        eq(ShotRoutes.buildSomBoxes(null, null, 1000, 2000, 500, 1000).size(), 0, "null snap");
        SnapshotCache.SnapshotEntry e1 = new SnapshotCache.SnapshotEntry(
                1, "@e1", "s1", "k1", 1, 1, "p", "button", "OK", "OK", "", "", "Button", "",
                new Rect(100, 200, 300, 400), 200, 300,
                true, false, false, false, false, false, false, true, true, false, true);
        SnapshotCache.SnapshotEntry eNonAct = new SnapshotCache.SnapshotEntry(
                2, "@e2", "s2", "k2", 2, 1, "p", "text", "Lbl", "Lbl", "", "", "TextView", "",
                new Rect(100, 200, 300, 400), 200, 300,
                false, false, false, false, false, false, false, true, true, false, false);
        SnapshotCache.SnapshotEntry eOut = new SnapshotCache.SnapshotEntry(
                3, "@e3", "s3", "k3", 3, 1, "p", "button", "Far", "Far", "", "", "Button", "",
                new Rect(800, 800, 900, 900), 850, 850,
                true, false, false, false, false, false, false, true, true, false, true);
        SnapshotCache.DisplaySnapshot ds = new SnapshotCache.DisplaySnapshot(
                0, 1L, 0L, "p", "a", 1000, 2000, Arrays.asList(e1, eNonAct, eOut),
                Collections.<String, SnapshotCache.SnapshotEntry>emptyMap(),
                Collections.<Integer, SnapshotCache.SnapshotEntry>emptyMap(), 2, 0);
        SnapshotCache.SnapshotResult snap = new SnapshotCache.SnapshotResult(
                ds, "full", false, "", Collections.<SnapshotCache.DiffEntry>emptyList());
        List<ScreenAnnotator.SomBox> croppedBoxes = ShotRoutes.buildSomBoxes(
                snap, new Rect(50, 100, 550, 1100), 1000, 2000, 250, 500);
        eq(croppedBoxes.size(), 1, "only intersecting actionable entry kept");
        Rect b = croppedBoxes.get(0).bounds;
        eq(b.left + "," + b.top + "," + b.right + "," + b.bottom, "25,50,125,150", "crop-scaled box");
    }

    private static void verifyDeliverAndSemaphores() throws Exception {
        // deliverEncodedShot: 304 vs binary vs b64 JSON
        byte[] fakePng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47};
        RecordingWriter w304 = new RecordingWriter();
        ShotRoutes.deliverEncodedShot(w304, 0, false, "image/png", fakePng,
                100, 200, 1080, 2400, "00ff", null, "\"0-tag\"", false, "W/\"0-tag\"");
        eq(w304.code, 304, "deliver 304");
        check(w304.notModified && w304.writes == 1, "deliver 304 single write");

        RecordingWriter wBin = new RecordingWriter();
        ShotRoutes.deliverEncodedShot(wBin, 0, false, "image/png", fakePng,
                100, 200, 1080, 2400, "00ff", null, "\"0-tag\"", false, "\"miss\"");
        eq(wBin.code, 200, "deliver bin");
        eq(wBin.contentType, "image/png", "deliver mime");
        eq(wBin.body.length, 4, "deliver bytes");

        RecordingWriter wB64 = new RecordingWriter();
        ShotRoutes.deliverEncodedShot(wB64, 2, true, "image/jpeg", fakePng,
                100, 200, 1080, 2400, "abcd", "77", "\"2-som-77\"", true, "\"2-som-77\"");
        eq(wB64.code, 200, "b64 ignores 304 and returns JSON");
        eq(wB64.json.optInt("display", -1), 2, "som display");
        check(wB64.json.optBoolean("som", false), "som flag");
        eq(wB64.json.optLong("frame_seq", -1L), 77L, "som frame_seq");
        eq(wB64.json.optString("etag", ""), "2-som-77", "stripped etag");
        eq(wB64.json.optString("base64", ""), "iVBORw==", "base64 body");

        // Long-lived independent semaphores + display_mismatch precheck
        final AtomicInteger streamCalls = new AtomicInteger(0);
        final AtomicInteger jsonCalls = new AtomicInteger(0);
        ShotRoutes.CoreGateway gw = new ShotRoutes.CoreGateway() {
            @Override public JSONObject checkDisplayMismatch(Context ctx, int d) {
                return d == 99 ? Json.error("display_mismatch") : null;
            }
            @Override public int[] screenSize(Context ctx, int d) { return new int[]{720, 1280}; }
            @Override public VscreenManager.CoreResponse request(
                    Context ctx, int d, String m, String path, JSONObject body, int t) {
                jsonCalls.incrementAndGet();
                return new VscreenManager.CoreResponse(200, "application/json",
                        "{\"ok\":true,\"base64\":\"AA==\"}".getBytes(StandardCharsets.UTF_8));
            }
            @Override public VscreenManager.CoreResponse streamRequest(
                    Context ctx, int d, String m, String path, Map<String, String> h,
                    VscreenManager.StreamConsumer c, int t) throws IOException {
                streamCalls.incrementAndGet();
                Map<String, String> rh = new LinkedHashMap<>();
                rh.put("etag", "\"vs-1\"");
                c.onHeaders(304, "", 0L, rh);
                return new VscreenManager.CoreResponse(304, "", new byte[0], rh);
            }
        };
        ShotRoutes sr = new ShotRoutes(null, 40L, gw);

        // Hold main lock -> display=0 returns 503 screenshot_busy, while display=2 still succeeds
        sr.mainScreenshotLock.acquire();
        try {
            RecordingWriter busyMain = new RecordingWriter();
            sr.screenShot(shotReq("display=0", Collections.<String, String>emptyMap()), busyMain);
            eq(busyMain.code, 503, "main lock busy");
            eq(busyMain.json.optString("error", ""), "screenshot_busy", "main screenshot_busy");

            RecordingWriter okVs = new RecordingWriter();
            sr.screenShot(shotReq("display=2", Collections.<String, String>emptyMap()), okVs);
            eq(okVs.code, 304, "vscreen independent of main lock");
            eq(streamCalls.get(), 1, "streamRequest called once");
        } finally {
            sr.mainScreenshotLock.release();
        }

        // Hold vscreen lock -> display=2 returns 503 screenshot_busy, display=99 still returns 409 mismatch before lock,
        // and display=0 acquires main lock (hits noService 503 accessibility_service_not_connected, not screenshot_busy)
        sr.vscreenScreenshotLock.acquire();
        try {
            RecordingWriter busyVs = new RecordingWriter();
            sr.screenShot(shotReq("display=2", Collections.<String, String>emptyMap()), busyVs);
            eq(busyVs.code, 503, "vscreen lock busy");
            eq(busyVs.json.optString("error", ""), "screenshot_busy", "vscreen screenshot_busy");

            RecordingWriter mismatch = new RecordingWriter();
            sr.screenShot(shotReq("display=99", Collections.<String, String>emptyMap()), mismatch);
            eq(mismatch.code, 200, "display_mismatch status");
            eq(mismatch.json.optString("error", ""), "display_mismatch", "display_mismatch checked before lock");

            RecordingWriter mainFree = new RecordingWriter();
            sr.screenShot(shotReq("display=0", Collections.<String, String>emptyMap()), mainFree);
            eq(mainFree.code, 503, "main lock free");
            eq(mainFree.json.optString("error", ""), "accessibility_service_not_connected", "main reached service check");
        } finally {
            sr.vscreenScreenshotLock.release();
        }

        // b64=1 uses JSON request path, never streamRequest
        int beforeStream = streamCalls.get();
        RecordingWriter vsB64 = new RecordingWriter();
        sr.screenShot(shotReq("display=2&b64=1", Collections.<String, String>emptyMap()), vsB64);
        eq(vsB64.code, 200, "vscreen b64 json");
        eq(vsB64.json.optInt("display", -1), 2, "vscreen b64 display injected");
        eq(jsonCalls.get(), 1, "b64 used request()");
        eq(streamCalls.get(), beforeStream, "b64 did not use streamRequest()");
    }

    private static void runLiveHttpServer() throws Exception {
        ShotRoutes.CoreGateway gw = new ShotRoutes.CoreGateway() {
            @Override public JSONObject checkDisplayMismatch(Context ctx, int d) { return null; }
            @Override public int[] screenSize(Context ctx, int d) { return new int[]{720, 1280}; }
            @Override public VscreenManager.CoreResponse request(
                    Context ctx, int d, String m, String path, JSONObject body, int t) {
                if (d == 4) {
                    return new VscreenManager.CoreResponse(403, "application/json",
                            "{\"ok\":false,\"error\":\"protected_package_blocked\"}".getBytes(StandardCharsets.UTF_8));
                }
                if (d == 5) {
                    return new VscreenManager.CoreResponse(502, "text/plain",
                            "not-json".getBytes(StandardCharsets.UTF_8));
                }
                return new VscreenManager.CoreResponse(200, "application/json",
                        "{\"ok\":true,\"base64\":\"AQID\"}".getBytes(StandardCharsets.UTF_8));
            }
            @Override public VscreenManager.CoreResponse streamRequest(
                    Context ctx, int d, String m, String path, Map<String, String> h,
                    VscreenManager.StreamConsumer c, int t) throws IOException {
                Map<String, String> rh = new LinkedHashMap<>();
                rh.put("x-droidhand-width", "720");
                rh.put("x-droidhand-height", "1280");
                rh.put("x-frame-seq", "9");
                rh.put("etag", "\"vs-9\"");
                if (d == 2 && h != null && "\"vs-9\"".equals(h.get("If-None-Match"))) {
                    c.onHeaders(304, "", 0L, rh);
                    return new VscreenManager.CoreResponse(304, "", new byte[0], rh);
                }
                if (d == 2) {
                    byte[] payload = "PNG-BYTES".getBytes(StandardCharsets.ISO_8859_1);
                    OutputStream out = c.onHeaders(200, "image/png", payload.length, rh);
                    out.write(payload);
                    out.flush();
                    return new VscreenManager.CoreResponse(200, "image/png", new byte[0], rh);
                }
                if (d == 3) {
                    // Mid-stream abort AFTER headers committed: write 4 of 10 bytes then throw
                    OutputStream out = c.onHeaders(200, "image/png", 10L, rh);
                    out.write(new byte[]{1, 2, 3, 4});
                    out.flush();
                    throw new IOException("mid_stream_reset");
                }
                if (d == 6) {
                    // Pre-commit IOException -> core_unreachable JSON
                    throw new IOException("connect_refused");
                }
                return new VscreenManager.CoreResponse(404, "application/json",
                        "{\"ok\":false,\"error\":\"display_not_found\"}".getBytes(StandardCharsets.UTF_8));
            }
        };
        ShotRoutes sr = new ShotRoutes(null, 50L, gw);
        BridgeRoutes routes = new BridgeRoutes();
        routes.getPublic("/health", req -> Json.ok());
        routes.getStream("/screen/shot", sr::screenShot);

        ServerSocket ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2, 4, 5L, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(8));
        final HttpServer server = new HttpServer(
                "tok-shot", routes, ss.getLocalPort(), pool,
                () -> System.nanoTime() / 1_000_000L, () -> {}, () -> {},
                800L, 800L, 4000L, 1000L);
        System.out.println("PORT=" + ss.getLocalPort());
        System.out.flush();
        try {
            while (true) {
                Socket client = ss.accept();
                server.handle(client);
            }
        } catch (IOException ignored) {
            // 宿主测试关闭进程时退出回环监听
        } finally {
            ss.close();
            pool.shutdownNow();
        }
    }
}
"""


def _recv_http_response(sock: socket.socket) -> tuple[int, dict[str, str], bytes]:
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = sock.recv(4096)
        if not chunk:
            break
        buf += chunk
    head, _, rest = buf.partition(b"\r\n\r\n")
    lines = head.decode("iso-8859-1").split("\r\n")
    status = int(lines[0].split()[1])
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    if status == 304:
        return status, headers, rest
    cl = int(headers.get("content-length", "0"))
    while len(rest) < cl:
        chunk = sock.recv(4096)
        if not chunk:
            break
        rest += chunk
    return status, headers, rest[:cl]


class ShotRoutesTests(unittest.TestCase):
    def test_shot_routes_ownership_and_empty_tree_grid_fallback_contract(self):
        http_src = (support.JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        shot_src = (support.JAVA_DIR / "ShotRoutes.java").read_text(encoding="utf-8")
        ann_src = (support.JAVA_DIR / "ScreenAnnotator.java").read_text(encoding="utf-8")

        self.assertIn("private final ShotRoutes shotRoutes;", http_src)
        self.assertEqual(http_src.count("new ShotRoutes("), 1)
        self.assertIn("shotRoutes::screenShot", http_src)
        self.assertNotIn("mainScreenshotLock", http_src)
        self.assertNotIn("vscreenScreenshotLock", http_src)

        self.assertIn("final Semaphore mainScreenshotLock = new Semaphore(1);", shot_src)
        self.assertIn("final Semaphore vscreenScreenshotLock = new Semaphore(1);", shot_src)
        self.assertIn("if (boxes == null || boxes.isEmpty())", ann_src)
        self.assertIn("ScreenGrid.draw(source)", ann_src)
        self.assertIn("if (grid && !boxes.isEmpty())", shot_src)

    def test_shot_routes_jvm_locks_etag_som_and_streaming_lifecycle(self):
        javac, java = shutil.which("javac"), shutil.which("java")
        if not javac or not java:
            self.skipTest("javac/java not available")
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            b64_shim = base / "shim/android/util/Base64.java"
            b64_shim.parent.mkdir(parents=True, exist_ok=True)
            b64_shim.write_text(_BASE64_SHIM, encoding="utf-8")
            run_cp, has_android = support.compile_jvm_probe(
                base, "ShotRoutesProbe", _SHOT_PROBE_JAVA, javac=javac,
            )
            if not has_android:
                self.skipTest("android.jar not available for full ShotRoutes JVM probe")
            proc = subprocess.Popen(
                [java, "-cp", run_cp, "com.local.droidhand.ShotRoutesProbe"],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            )
            try:
                assert proc.stdout is not None and proc.stderr is not None
                ready = proc.stdout.readline().strip()
                if not ready.startswith("PORT="):
                    self.fail(f"ShotRoutesProbe failed: {ready!r} err={proc.stderr.read()}")
                self._verify_streaming_lifecycle(int(ready.split("=", 1)[1]))
            finally:
                proc.kill()
                proc.wait(timeout=5)
                if proc.stdout:
                    proc.stdout.close()
                if proc.stderr:
                    proc.stderr.close()

    def _verify_streaming_lifecycle(self, port: int):
        # 1. Keep-alive reuse across 304 Not Modified -> 200 raw binary PNG stream -> /health
        with socket.create_connection(("127.0.0.1", port), timeout=3) as s:
            s.settimeout(3.0)
            s.sendall(
                f"GET /screen/shot?display=2 HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n"
                "X-DroidHand-Token: tok-shot\r\nIf-None-Match: \"vs-9\"\r\n\r\n".encode()
            )
            st1, h1, body1 = _recv_http_response(s)
            self.assertEqual(st1, 304)
            self.assertEqual(body1, b"")
            self.assertEqual(h1.get("etag"), "\"vs-9\"")
            self.assertEqual(h1.get("connection"), "keep-alive")

            s.sendall(
                f"GET /screen/shot?display=2 HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n"
                "X-DroidHand-Token: tok-shot\r\n\r\n".encode()
            )
            st2, h2, body2 = _recv_http_response(s)
            self.assertEqual(st2, 200)
            self.assertEqual(h2.get("content-type"), "image/png")
            self.assertEqual(h2.get("x-droidhand-width"), "720")
            self.assertEqual(h2.get("x-frame-seq"), "9")
            self.assertEqual(body2, b"PNG-BYTES")

            s.sendall(f"GET /health HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n\r\n".encode())
            st3, _, body3 = _recv_http_response(s)
            self.assertEqual(st3, 200)
            self.assertTrue(json.loads(body3.decode())["ok"])

        # 2. Mid-stream abort AFTER 200 headers committed -> closes once, NO second HTTP response
        with socket.create_connection(("127.0.0.1", port), timeout=3) as s:
            s.settimeout(3.0)
            s.sendall(
                f"GET /screen/shot?display=3 HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n"
                "X-DroidHand-Token: tok-shot\r\n\r\n".encode()
            )
            raw = b""
            while True:
                chunk = s.recv(4096)
                if not chunk:
                    break
                raw += chunk
            self.assertEqual(raw.count(b"HTTP/1.1 "), 1)
            head, _, partial = raw.partition(b"\r\n\r\n")
            self.assertIn(b"HTTP/1.1 200 OK", head)
            self.assertEqual(partial, b"\x01\x02\x03\x04")
            self.assertNotIn(b"internal_error", raw)

        # 3. Pre-commit IOException -> single 200 JSON core_unreachable
        for path, exp_code, exp_err in (
            ("/screen/shot?display=6", 200, "core_unreachable"),
            ("/screen/shot?display=4&b64=1", 403, "protected_package_blocked"),
            ("/screen/shot?display=5&b64=1", 200, "vscreen_snapshot_failed"),
            ("/screen/shot?display=7", 404, "display_not_found"),
            ("/screen/shot?display=2&crop=bad", 400, "invalid_parameter"),
        ):
            with socket.create_connection(("127.0.0.1", port), timeout=3) as s:
                s.settimeout(3.0)
                s.sendall(
                    f"GET {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\n"
                    "X-DroidHand-Token: tok-shot\r\nConnection: close\r\n\r\n".encode()
                )
                st, _, body = _recv_http_response(s)
                self.assertEqual(st, exp_code, path)
                self.assertEqual(json.loads(body.decode())["error"], exp_err, path)


if __name__ == "__main__":
    unittest.main()
