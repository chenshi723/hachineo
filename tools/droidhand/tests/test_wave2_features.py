# SPDX-License-Identifier: Apache-2.0
import base64
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler
from unittest.mock import patch
import xml.etree.ElementTree as ET

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
ANDROID_NS = support.ANDROID_NS

SPEC = importlib.util.spec_from_file_location("droidhand", ROOT / "droidhand.py")
cli = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cli)


def _make_sample_jpeg_bytes(width: int = 120, height: int = 240) -> bytes:
    from PIL import Image
    img = Image.new("RGB", (width, height), (24, 48, 96))
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=75)
    return buf.getvalue()


class Wave2FeaturesTests(unittest.TestCase):
    @contextlib.contextmanager
    def _http_server(self, handler_cls, *, threaded: bool = False):
        with support.loopback_http_server(handler_cls, threaded=threaded) as server:
            yield server

    # ------------------------------------------------------------------
    # R2.1: ScreenAnnotator SoM + dHash + crop
    # ------------------------------------------------------------------

    def test_screen_annotator_and_shot_som_crop_contracts(self):
        sa_src = support.read_java_domain("annotator")
        self.assertIn("drawSom(", sa_src)
        self.assertIn("computeDHash(", sa_src)
        self.assertIn("cropBitmap(", sa_src)
        self.assertIn("ScreenGrid.draw(source)", sa_src)
        self.assertIn("%016x", sa_src)

        http_src = support.read_java_domain("bridge")
        self.assertIn("buildSomBoxes(", http_src)
        self.assertIn("parseCropRect(", http_src)
        self.assertIn("If-None-Match", http_src.replace("if-none-match", "If-None-Match"))

        # CLI crop validation rejects malformed / out-of-range crop before network
        with patch.object(cli, "Client") as mock_client:
            for bad_crop in ("10,20,30", "100,100,100,200", "100,100,1001,200"):
                with self.subTest(bad_crop=bad_crop):
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        rc = cli.main([
                            "--url", "http://127.0.0.1:18765", "--token", "tok", "--json",
                            "shot", "--crop", bad_crop, "--norm",
                        ])
                    self.assertEqual(rc, 2)
                    self.assertEqual(json.loads(out.getvalue())["error"], "invalid_arguments")
            mock_client.return_value.raw.assert_not_called()
            mock_client.return_value.json.assert_not_called()

        # Valid --som --crop --norm sends expected query params
        seen_paths = []
        jpg_bytes = _make_sample_jpeg_bytes(80, 80)

        class FakeClient:
            base = "http://127.0.0.1:18765"
            last_headers = {"x-droidhand-width": "80", "x-droidhand-height": "80"}

            def raw(self, path, extra_headers=None):
                seen_paths.append(path)
                return jpg_bytes, "image/jpeg"

        with tempfile.TemporaryDirectory() as directory:
            out_path = Path(directory) / "crop.jpg"
            with patch.object(cli, "Client", return_value=FakeClient()):
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    rc = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok", "--json",
                        "shot", str(out_path), "--som", "--crop", "100,200,500,600", "--norm",
                    ])
            self.assertEqual(rc, 0)
            self.assertIn("som=1", seen_paths[0])
            self.assertIn("crop=100,200,500,600", seen_paths[0])
            self.assertIn("norm_crop=1", seen_paths[0])

    # ------------------------------------------------------------------
    # R2.2: BatchExecutor declarative local macro engine
    # ------------------------------------------------------------------

    def test_batch_executor_contracts_and_cli_batch(self):
        be_src = support.read_java_domain("batch")
        self.assertIn("DISMISS_WHITELIST", be_src)
        for allowed in ("跳过", "关闭", "以后再说", "暂不", "取消", "我知道了", "skip", "close", "not now", "later", "dismiss", "cancel"):
            self.assertIn(f'"{allowed}"', be_src)
        self.assertIn("dismiss_text_not_allowed", be_src)
        self.assertIn("bottom_reached", be_src)
        self.assertIn("computeScreenFingerprint", be_src)
        self.assertIn("ScreenAnnotator.computeDHash", be_src)
        self.assertIn("SafetyPolicy.isKillSwitchActive()", be_src)
        self.assertIn("service.checkActionSafety(", be_src)
        self.assertIn("service.checkPasswordSafety(", be_src)
        self.assertIn("SnapshotCache.clear(", be_src)

        # CLI batch with file & inline JSON
        received = []

        class FakeClient:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                received.append((path, method, payload))
                return {"ok": True, "completed": len(payload["steps"]), "results": []}

        with tempfile.TemporaryDirectory() as directory:
            macro_file = Path(directory) / "macro.json"
            macro_file.write_text(json.dumps([
                {"op": "dismiss_if", "texts": ["跳过"]},
                {"op": "tap", "ref": "@e2"},
            ]), encoding="utf-8")
            with patch.object(cli, "Client", return_value=FakeClient()):
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    rc = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok", "--json",
                        "batch", str(macro_file), "--display", "4", "--policy", "safe",
                        "--observe", "auto", "--continue-on-error",
                    ])
            self.assertEqual(rc, 0)
            self.assertEqual(received[0][0], "/screen/batch")
            self.assertEqual(received[0][2]["display"], 4)
            self.assertEqual(received[0][2]["policy"], "safe")
            self.assertEqual(received[0][2]["observe"], "auto")
            self.assertFalse(received[0][2]["stop_on_error"])

    # ------------------------------------------------------------------
    # R2.3: droidhand-mcp.mjs 4-tool stdio JSON-RPC & session NDJSON
    # ------------------------------------------------------------------

    def test_mcp_server_stdio_4_tools_single_round_image_and_privacy_isolation(self):
        jpg_bytes = _make_sample_jpeg_bytes(64, 96)
        jpg_b64 = base64.b64encode(jpg_bytes).decode("ascii")
        recorded_requests = []

        class MockBridgeHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                recorded_requests.append(("GET", self.path, None))
                if self.path == "/health":
                    self._send_json(200, {"ok": True, "service": "droidhand", "port": self.server.server_port})
                    return
                if self.path.startswith("/screen/tree"):
                    self._send_json(200, {
                        "ok": True,
                        "mode": "full",
                        "rev": 3,
                        "package": "com.example.shop",
                        "activity": ".MainActivity",
                        "screen": [1080, 2340],
                        "count": 2,
                        "compact_text": '@e1 btn "搜索" (500,120)\n@e2 input "商品" (500,240)\n',
                    })
                    return
                if self.path.startswith("/screen/shot"):
                    self.send_response(200)
                    self.send_header("Content-Type", "image/jpeg")
                    self.send_header("Content-Length", str(len(jpg_bytes)))
                    self.send_header("X-DroidHand-Width", "64")
                    self.send_header("X-DroidHand-Height", "96")
                    self.send_header("X-DroidHand-DHash", "0f1e2d3c4b5a6978")
                    self.end_headers()
                    self.wfile.write(jpg_bytes)
                    return
                if self.path == "/vscreen/slots":
                    self._send_json(200, {"ok": True, "count": 1, "slots": [{"display_id": 5}]})
                    return
                if self.path == "/kill_switch":
                    self._send_json(200, {"ok": True, "active": False})
                    return
                self._send_json(404, {"ok": False, "error": "not_found"})

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
                recorded_requests.append(("POST", self.path, body))
                if self.path == "/screen/tap" and body.get("dry_run"):
                    self._send_json(428, {
                        "ok": False,
                        "error": "dry_run_preview",
                        "dry_run": True,
                        "preview_base64": jpg_b64,
                        "preview_mime": "image/jpeg",
                    })
                    return
                if self.path in ("/screen/tap", "/screen/blind_input", "/screen/batch"):
                    self._send_json(200, {
                        "ok": True,
                        "package": "com.example.shop",
                        "observation": {
                            "mode": "visual",
                            "rev": 4,
                            "package": "com.example.shop",
                            "compact_text": '@e1 btn "结果" (500,300)\n',
                            "tier": 1,
                            "visual_recommended": True,
                            "image": {
                                "mime": "image/jpeg",
                                "width": 64,
                                "height": 96,
                                "som": True,
                                "base64": jpg_b64,
                            },
                        },
                    })
                    return
                self._send_json(404, {"ok": False, "error": "not_found"})

            def _send_json(self, status, payload):
                raw = json.dumps(payload).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        with tempfile.TemporaryDirectory() as directory, self._http_server(MockBridgeHandler) as srv:
            env = support.make_isolated_mcp_env(directory, srv.server_port, token="mcp-test-token")
            mem_path = Path(env["DROIDHAND_APP_MEMORY"])

            rpc_requests = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "method": "notifications/initialized"},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.shop", "preset": "a11y_first", "text": "search box at top"},
                }},
                {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.eg.android.AlipayGphone", "text": "should be blocked"},
                }},
                {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {
                    "name": "dh_observe",
                    "arguments": {"mode": "both", "norm": True},
                }},
                {"jsonrpc": "2.0", "id": 6, "method": "tools/call", "params": {
                    "name": "dh_observe",
                    "arguments": {"mode": "tree", "package": "ha.chi.neo"},
                }},
                {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {
                    "name": "dh_act",
                    "arguments": {"action": "input", "blind": True, "x": 500, "y": 240, "norm": True, "text": "耳机", "observe": "auto"},
                }},
                {"jsonrpc": "2.0", "id": 8, "method": "tools/call", "params": {
                    "name": "dh_act",
                    "arguments": {"action": "tap", "x": 500, "y": 120, "dry_run": True},
                }},
                {"jsonrpc": "2.0", "id": 9, "method": "tools/call", "params": {
                    "name": "dh_batch",
                    "arguments": {"steps": [{"op": "tap", "ref": "@e1"}]},
                }},
                {"jsonrpc": "2.0", "id": 10, "method": "tools/call", "params": {
                    "name": "dh_batch",
                    "arguments": {"steps": [{"op": "assert", "package": "com.icbc"}]},
                }},
            ]
            proc, responses = support.run_mcp_rpc(rpc_requests, env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)

            # initialize
            self.assertEqual(responses[1]["result"]["serverInfo"]["name"], "droidhand")

            # tools/list -> exact 4 tools
            tools = responses[2]["result"]["tools"]
            self.assertEqual([t["name"] for t in tools], ["dh_observe", "dh_act", "dh_batch", "dh_manage"])

            # memory_record normal vs protected
            self.assertFalse(responses[3]["result"]["isError"])
            self.assertEqual(mem_path.stat().st_mode & 0o777, 0o600)
            self.assertTrue(responses[4]["result"]["isError"])
            self.assertIn("protected_package_blocked", responses[4]["result"]["content"][0]["text"])

            # dh_observe mode=both -> single round text + # app_hints + image content block
            obs_both = responses[5]["result"]
            self.assertFalse(obs_both["isError"])
            self.assertEqual(len(obs_both["content"]), 2)
            self.assertEqual(obs_both["content"][0]["type"], "text")
            self.assertIn("# app_hints (com.example.shop):", obs_both["content"][0]["text"])
            self.assertEqual(obs_both["content"][1]["type"], "image")
            self.assertEqual(obs_both["content"][1]["mimeType"], "image/jpeg")
            self.assertEqual(obs_both["content"][1]["data"], jpg_b64)

            # dh_observe host package blocked locally without hitting HTTP bridge
            self.assertTrue(responses[6]["result"]["isError"])
            self.assertIn("protected_package_blocked", responses[6]["result"]["content"][0]["text"])

            # dh_act blind input -> /screen/blind_input + image block + base64 stripped from text
            act_res = responses[7]["result"]
            self.assertFalse(act_res["isError"])
            self.assertEqual(act_res["content"][1]["type"], "image")
            self.assertNotIn(jpg_b64, act_res["content"][0]["text"])
            self.assertTrue(any(r[1] == "/screen/blind_input" for r in recorded_requests))

            # dh_act dry_run -> preview_base64 extracted to image block
            dry_res = responses[8]["result"]
            self.assertTrue(dry_res["isError"])
            self.assertEqual(dry_res["content"][1]["type"], "image")
            self.assertNotIn(jpg_b64, dry_res["content"][0]["text"])

            # dh_batch allowed vs protected step blocked
            self.assertFalse(responses[9]["result"]["isError"])
            self.assertTrue(responses[10]["result"]["isError"])
            self.assertIn("protected_package_blocked", responses[10]["result"]["content"][0]["text"])

    def test_cli_session_ndjson_persistent_mode(self):
        client_ports = []

        class SessionHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                client_ports.append(self.client_address[1])
                body = json.dumps({"ok": True, "service": "droidhand", "screen": [1080, 2340]}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self):
                client_ports.append(self.client_address[1])
                length = int(self.headers.get("Content-Length") or 0)
                req = json.loads(self.rfile.read(length).decode("utf-8"))
                body = json.dumps({"ok": True, "echo": req}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                self.wfile.write(body)

        with self._http_server(SessionHandler) as srv:
            ndjson_in = "\n".join([
                json.dumps({"id": "a", "argv": ["health"]}),
                "{not-json",
                json.dumps({"id": "b", "path": "/screen/tap", "method": "POST", "body": {"x": 10, "y": 20}}),
                json.dumps({"id": "c", "cmd": "quit"}),
            ]) + "\n"
            out = io.StringIO()
            with patch.object(sys, "stdin", io.StringIO(ndjson_in)), \
                 contextlib.redirect_stdout(out):
                rc = cli.main([
                    "--url", f"http://127.0.0.1:{srv.server_port}",
                    "--token", "session-tok", "session",
                ])
        self.assertEqual(rc, 0)
        lines = [json.loads(line) for line in out.getvalue().splitlines() if line.strip()]
        self.assertEqual(len(lines), 4)
        self.assertTrue(lines[0]["ok"] and lines[0]["id"] == "a")
        self.assertEqual(lines[1]["error"], "invalid_json")
        self.assertTrue(lines[2]["ok"] and lines[2]["result"]["echo"] == {"x": 10, "y": 20})
        self.assertTrue(lines[3]["closed"] and lines[3]["id"] == "c")
        self.assertEqual(len(set(client_ports)), 1)

    # ------------------------------------------------------------------
    # R2.4: IntentLauncher, DroidFileProvider, open / shortcuts / share
    # ------------------------------------------------------------------

    def test_intent_launcher_and_file_provider_contracts_and_cli_commands(self):
        il_src = support.read_java_domain("intent")
        for forbidden in ("file://", "intent:", "android-app:", "content://com.local.droidhand"):
            self.assertIn(forbidden, il_src)
        self.assertIn("Intent.ACTION_CALL", il_src)
        self.assertIn("Intent.ACTION_DIAL", il_src)
        self.assertIn("intent.setSelector(null)", il_src)
        self.assertIn("intent.removeFlags(GRANT_FLAGS_MASK)", il_src)
        self.assertIn("queryIntentActivities(", il_src)
        self.assertIn("resolveActivity(", il_src)
        self.assertIn("ProtectedPackages.isBlockedOrProtected", il_src)
        self.assertIn("PAYMENT_SHORTCUT_PATTERN", il_src)
        self.assertIn("isInsideOwnDataDir(", il_src)

        fp_src = support.read_java_domain("file_provider")
        self.assertIn('enforceReadOnlyMode(mode);', fp_src)
        self.assertIn('if (!"r".equals(mode))', fp_src)
        self.assertIn("Files.isSymbolicLink(", fp_src)
        self.assertIn("isInsideOwnDataDir(", fp_src)
        self.assertIn("MAX_FILE_BYTES = 32L * 1024L * 1024L", fp_src)
        self.assertIn("MAX_DIR_BYTES = 64L * 1024L * 1024L", fp_src)
        self.assertIn("TTL_MS = 3600_000L", fp_src)

        manifest = ET.parse(ROOT / "app" / "src" / "main" / "AndroidManifest.xml").getroot()
        providers = manifest.findall("application/provider")
        self.assertEqual(len(providers), 1)
        p_attrib = providers[0].attrib
        self.assertEqual(p_attrib[f"{ANDROID_NS}name"], ".DroidFileProvider")
        self.assertEqual(p_attrib[f"{ANDROID_NS}authorities"], "com.local.droidhand.fileprovider")
        self.assertEqual(p_attrib[f"{ANDROID_NS}exported"], "false")
        self.assertEqual(p_attrib[f"{ANDROID_NS}grantUriPermissions"], "true")

        # CLI open / shortcuts / share (including symlink rejection)
        calls = []

        class FakeClient:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                calls.append((path, method, payload))
                return {"ok": True, "package": "com.example.app", "shortcuts": []}

        with tempfile.TemporaryDirectory() as directory:
            real_file = Path(directory) / "photo.png"
            real_file.write_bytes(b"\x89PNG\r\n\x1a\n")
            sym_file = Path(directory) / "sym.png"
            os.symlink(real_file, sym_file)

            with patch.object(cli, "Client", return_value=FakeClient()):
                with contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "open", "wifi"]), 0)
                    self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "open", "https://example.com", "--display", "5"]), 0)
                    self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "shortcuts", "com.example.app", "--launch", "scan"]), 0)
                    self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "share", str(real_file), "--to", "com.example.app"]), 0)
                    # Symlink rejected locally before HTTP call
                    err_out = io.StringIO()
                    with contextlib.redirect_stdout(err_out):
                        rc_sym = cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "--json", "share", str(sym_file)])
                    self.assertEqual(rc_sym, 2)
                    self.assertEqual(json.loads(err_out.getvalue())["error"], "invalid_file")

        self.assertEqual(calls[0], ("/intent/start", "POST", {"alias": "wifi"}))
        self.assertEqual(calls[1], ("/intent/start", "POST", {"uri": "https://example.com", "display": 5}))
        self.assertEqual(calls[2], ("/app/shortcut", "POST", {"package": "com.example.app", "id": "scan"}))
        self.assertEqual(calls[3][0], "/intent/share")
        self.assertEqual(calls[3][2]["package"], "com.example.app")
        self.assertEqual(calls[3][2]["mime"], "image/png")

    # ------------------------------------------------------------------
    # R2.5 & R2.6: pinch / drag / curve / metaState / display 0 keys / wait
    # ------------------------------------------------------------------

    def test_advanced_gestures_key_routing_and_wait_multi_assertions(self):
        ic_src = support.read_java_domain("input")
        self.assertIn("TAP_DURATION_MS = 28", ic_src)
        self.assertIn("quadTo(", ic_src)
        self.assertIn("continueStroke(", ic_src)
        self.assertIn(".addStroke(s0)", ic_src)
        self.assertIn(".addStroke(s1)", ic_src)

        http_src = support.read_java_domain("bridge")
        self.assertIn("VscreenManager.input(context, 0, payload)", http_src)

        calls = []

        class FakeClient:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                calls.append((path, method, payload))
                if path.startswith("/screen/wait"):
                    return {"ok": True, "matched_condition": "any", "matched_value": "同意", "waited_ms": 42}
                return {"ok": True}

        with patch.object(cli, "Client", return_value=FakeClient()):
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "pinch", "500", "500", "--scale", "1.5", "--norm"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "drag", "100", "200", "800", "900", "--hold-start", "350", "--dwell-end", "200", "--norm"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "swipe", "100", "200", "800", "200", "--curve", "60", "--norm"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "key", "ctrl+a"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "--json", "wait", "--any", "同意|跳过", "--package", "com.demo", "--stable"]), 0)

        self.assertEqual(calls[0][0], "/screen/pinch")
        self.assertEqual(calls[0][2]["scale"], 1.5)
        self.assertEqual(calls[1][0], "/screen/drag")
        self.assertEqual((calls[1][2]["hold_start"], calls[1][2]["dwell_end"]), (350, 200))
        self.assertEqual(calls[2][0], "/screen/swipe")
        self.assertEqual(calls[2][2]["curve"], 60.0)
        self.assertEqual(calls[3][0], "/screen/key")
        self.assertEqual(calls[3][2]["key"], "ctrl+a")
        self.assertIn("/screen/wait?", calls[4][0])
        self.assertIn("stable=1", calls[4][0])
        self.assertIn("package=com.demo", calls[4][0])

        # --gone without --text/--desc/--any fails locally
        with contextlib.redirect_stdout(io.StringIO()):
            rc_gone = cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "--json", "wait", "--gone", "--package", "com.demo"])
        self.assertEqual(rc_gone, 2)

    # ------------------------------------------------------------------
    # R2.7: SafetyPolicy L2 + kill_switch + --trace / replay.html
    # ------------------------------------------------------------------

    def test_safety_policy_and_kill_switch_contracts_and_cli(self):
        sp_src = support.read_java_domain("safety")
        self.assertIn("CONFIRM_TOKEN_TTL_MS = 30_000L", sp_src)
        self.assertIn("MAX_TOKEN_CACHE_SIZE = 32", sp_src)
        self.assertIn("static boolean isKillSwitchActive()", sp_src)
        self.assertIn("static void setKillSwitchActive(boolean active)", sp_src)
        self.assertIn("static boolean toggleKillSwitch()", sp_src)
        self.assertIn("static void setKillSwitchListener(Runnable listener)", sp_src)
        self.assertIn("static boolean isL2HighRiskText(String text)", sp_src)
        self.assertIn("static JSONObject checkOrCreateConfirmation(", sp_src)
        self.assertIn("static String previewWithRedBoxBase64(", sp_src)

        fgs_src = support.read_java_domain("bridge_service")
        self.assertIn("ACTION_KILL_SWITCH", fgs_src)
        self.assertIn("急停 AI", fgs_src)
        self.assertIn("恢复 AI", fgs_src)
        self.assertIn("SafetyPolicy.setKillSwitchListener(", fgs_src)

        gate_body = support.extract_java_method(sp_src, r"JSONObject\s+checkRequestGate\s*\([^)]*\)")
        self.assertIn("isKillSwitchActive()", gate_body)
        http_src = support.read_java_domain("bridge")
        for fn in ("appLaunch", "appShortcutLaunch", "intentStart", "intentShare",
                   "screenWait", "screenTap", "screenInput", "screenBlindInput",
                   "screenSwipe", "screenPinch", "screenDrag", "screenKey",
                   "screenBatch", "clipboardSet", "notificationsReply",
                   "vscreenCreate", "vscreenSlotCreate"):
            body = support.extract_java_method(http_src, rf"JSONObject\s+{fn}\s*\([^)]*\)")
            self.assertTrue(
                "SafetyPolicy.isKillSwitchActive()" in body
                or ("SafetyPolicy.checkRequestGate(" in body and "true)" in body),
                fn,
            )

        # CLI kill-switch & --policy safe --dry-run --confirm-token
        calls = []

        class FakeClient:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                calls.append((path, method, payload))
                if path == "/kill_switch" and method == "POST":
                    return {"ok": True, "active": payload["active"]}
                if path == "/screen/tap":
                    return {"ok": False, "error": "confirmation_required", "http": 428, "confirm_token": "tok30s"}
                return {"ok": True, "active": False}

        with patch.object(cli, "Client", return_value=FakeClient()):
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "--json", "kill-switch", "--on"]), 0)
                rc_l2 = cli.main([
                    "--url", "http://127.0.0.1:18765", "--token", "t", "--json",
                    "tap", "--text", "确认支付", "--policy", "safe", "--dry-run", "--confirm-token", "tok30s",
                ])
        self.assertEqual(rc_l2, 1)
        self.assertEqual(calls[0], ("/kill_switch", "POST", {"active": True}))
        self.assertEqual(calls[1][2]["policy"], "safe")
        self.assertTrue(calls[1][2]["dry_run"])
        self.assertEqual(calls[1][2]["confirm_token"], "tok30s")

    def test_trace_recording_trajectory_redaction_and_replay_html_and_video(self):
        jpg_bytes = _make_sample_jpeg_bytes(100, 180)

        class TraceClient:
            base = "http://127.0.0.1:18765"
            last_headers = {
                "content-type": "image/jpeg",
                "x-droidhand-screen-width": "1080",
                "x-droidhand-screen-height": "2340",
            }

            def __init__(self, mode):
                self.mode = mode

            def json(self, path, method="GET", payload=None):
                if self.mode == "protected":
                    return {
                        "ok": False,
                        "error": "protected_package_blocked",
                        "package": "com.eg.android.AlipayGphone",
                        "token": "leak-tok-999",
                        "nodes": [{"text": "secret"}],
                    }
                return {
                    "ok": True,
                    "package": "com.example.normal",
                    "token": "secret-token-value",
                    "text": '<script>alert("xss")</script>',
                }

            def raw(self, path, extra_headers=None):
                return jpg_bytes, "image/jpeg"

            def close(self):
                pass

        with tempfile.TemporaryDirectory() as directory:
            trace_dir = Path(directory) / "trace"

            # Step 1: normal tap -> records annotated keyframe + redacts token
            with patch.object(cli, "Client", return_value=TraceClient("normal")):
                with contextlib.redirect_stdout(io.StringIO()):
                    rc1 = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "secret-token-value",
                        "--trace", str(trace_dir), "--json",
                        "tap", "500", "500", "--norm",
                    ])
            self.assertEqual(rc1, 0)

            # Step 2: protected package -> protected_stopped=True, no keyframe written, nodes stripped
            with patch.object(cli, "Client", return_value=TraceClient("protected")):
                with contextlib.redirect_stdout(io.StringIO()):
                    rc2 = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "secret-token-value",
                        "--trace", str(trace_dir), "--json",
                        "input", "super-secret-pw", "--x", "500", "--y", "500",
                    ])
            self.assertEqual(rc2, 1)

            jsonl_path = trace_dir / "trace.jsonl"
            events = [json.loads(line) for line in jsonl_path.read_text(encoding="utf-8").splitlines() if line.strip()]
            self.assertEqual(len(events), 2)
            self.assertEqual(jsonl_path.stat().st_mode & 0o777, 0o600)

            ev1, ev2 = events
            self.assertFalse(ev1["protected_stopped"])
            self.assertEqual(ev1["result"]["token"], "***")
            self.assertNotIn("secret-token-value", json.dumps(ev1))
            kf1 = trace_dir / ev1["keyframe"]
            self.assertTrue(kf1.is_file())
            self.assertGreater(kf1.stat().st_size, 0)

            self.assertTrue(ev2["protected_stopped"])
            self.assertNotIn("keyframe", ev2)
            self.assertNotIn("nodes", ev2["result"])
            self.assertNotIn("super-secret-pw", json.dumps(ev2))
            self.assertNotIn("leak-tok-999", json.dumps(ev2))

            # replay HTML escapes XSS payload
            replay_html = (trace_dir / "replay.html").read_text(encoding="utf-8")
            self.assertNotIn('<script>alert("xss")</script>', replay_html)
            self.assertIn("&lt;script&gt;", replay_html)
            self.assertIn("PROTECTED_REDACTED", replay_html)

            # replay --video uses ffmpeg if installed to produce replay.mp4
            if shutil.which("ffmpeg"):
                out_vid = io.StringIO()
                with contextlib.redirect_stdout(out_vid):
                    rc_vid = cli.main(["--json", "replay", str(trace_dir), "--video"])
                self.assertEqual(rc_vid, 0, out_vid.getvalue())
                vid_payload = json.loads(out_vid.getvalue())
                self.assertTrue(vid_payload["ok"])
                self.assertTrue(Path(vid_payload["video"]).is_file())
                self.assertGreater(Path(vid_payload["video"]).stat().st_size, 0)

    # ------------------------------------------------------------------
    # Gate 2 regressions: P0-SEC-2, P1-SEC-5, P1-SEC-3, wait gone, CLI/MCP
    # ------------------------------------------------------------------

    def test_gate2_p0_sec_2_and_p1_sec_5_l2_resolution_and_safety_ordering(self):
        st_body = support.extract_java_method("bridge", r"JSONObject\s+screenTap\s*\([^)]*\)")
        support.assert_in_order(
            self,
            st_body,
            "service.resolveTargetByText(",
            "if (target != null && target.password)",
            "String l2Label = (target != null && target.found",
            "checkL2Gate(service, display, actionName, l2Label, l2Bounds",
            "service.tapByText(",
        )

        be_src = support.read_java_domain("batch")
        tap_body = support.extract_java_method(be_src, r"JSONObject\s+executeTapStep\s*\([^)]*\)")
        support.assert_in_order(
            self,
            tap_body,
            "service.resolveTargetByText(",
            "service.checkActionSafety(",
            "service.checkPasswordSafety(",
            "resolvedInfo.label",
            "resolvedInfo.bounds",
            "checkL2Gate(",
            "service.tapByText(",
        )

        # P1-SEC-5: BatchExecutor.executeBlindInputStep runs checkActionSafety & checkPasswordSafety BEFORE checkL2Gate
        bi_body = support.extract_java_method(be_src, r"JSONObject\s+executeBlindInputStep\s*\([^)]*\)")
        support.assert_in_order(
            self,
            bi_body,
            "service.checkActionSafety(",
            "service.checkPasswordSafety(",
            "checkL2Gate(",
            "service.blindInput(",
        )

    def test_gate2_p1_sec_3_uri_scheme_userinfo_and_data_dir_containment(self):
        il_src = support.read_java_domain("intent")
        self.assertIn("parsedCheck = Uri.parse(uriStr);", il_src)
        for prefix in ('lowerUri.startsWith("file:")', 'lowerUri.startsWith("intent:")', 'lowerUri.startsWith("android-app:")'):
            self.assertIn(prefix, il_src)
        self.assertIn('"file".equals(scheme)', il_src)
        self.assertIn('"intent".equals(scheme)', il_src)
        self.assertIn('"android-app".equals(scheme)', il_src)
        self.assertIn("auth.lastIndexOf('@')", il_src)
        self.assertIn('lowerAuth.startsWith("com.local.droidhand")', il_src)

        fn_body = support.extract_java_method("file_provider", r"boolean\s+isInsideOwnDataDir\s*\([^)]*\)")
        self.assertIn('new File("/data/data/" + pkg)', fn_body)
        self.assertIn('new File("/data/user_de/0/" + pkg)', fn_body)
        self.assertIn("info.dataDir", fn_body)
        self.assertIn("getCanonicalFile().getPath()", fn_body)

    def test_gate2_evaluate_wait_once_gone_with_empty_included(self):
        ew_body = support.extract_java_method("a11y", r"JSONObject\s+evaluateWaitOnce\s*\([^)]*\)")
        empty_block = support.extract_java_block(ew_body, r"if\s*\(\s*included\.isEmpty\(\)\s*\)")
        self.assertIn('empty.put("query_matched", gone);', empty_block)
        self.assertIn('empty.put("any_matched", gone);', empty_block)
        self.assertIn('empty.put("pkg_matched", gone && !pkgExpected.isEmpty());', empty_block)
        self.assertIn('out.put("query_matched", gone ? !found : found);', ew_body)
        self.assertIn('out.put("any_matched", gone ? !anyFound : anyFound);', ew_body)

    def test_gate2_cli_session_invalid_arg_type_survives_and_continues(self):
        class SessionHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                body = json.dumps({"ok": True, "service": "droidhand", "screen": [1080, 2340]}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                self.wfile.write(body)

        with self._http_server(SessionHandler) as srv:
            ndjson_in = "\n".join([
                json.dumps({"id": "bad_type", "argv": ["tap", "not_an_int", "500", "--norm"]}),
                json.dumps({"id": "after", "argv": ["health"]}),
                json.dumps({"id": "done", "cmd": "quit"}),
            ]) + "\n"
            out = io.StringIO()
            with patch.object(sys, "stdin", io.StringIO(ndjson_in)), \
                 contextlib.redirect_stdout(out):
                rc = cli.main([
                    "--url", f"http://127.0.0.1:{srv.server_port}",
                    "--token", "session-tok", "session",
                ])
        self.assertEqual(rc, 0)
        lines = [json.loads(line) for line in out.getvalue().splitlines() if line.strip()]
        self.assertEqual(len(lines), 3)
        self.assertEqual(lines[0]["id"], "bad_type")
        self.assertFalse(lines[0]["ok"])
        self.assertEqual(lines[0]["result"]["error"], "invalid_arguments")
        self.assertEqual(lines[1]["id"], "after")
        self.assertTrue(lines[1]["ok"])
        self.assertEqual(lines[2]["id"], "done")
        self.assertTrue(lines[2]["closed"])

    def test_gate2_cli_trace_find_matches_stops_shot_redacts_secrets_and_keeps_argv(self):
        jpg_bytes = _make_sample_jpeg_bytes(64, 96)
        raw_calls = []

        class TraceClient:
            base = "http://127.0.0.1:18765"
            last_headers = {
                "content-type": "image/jpeg",
                "x-droidhand-screen-width": "1080",
                "x-droidhand-screen-height": "2340",
            }

            def __init__(self, mode):
                self.mode = mode

            def json(self, path, method="GET", payload=None):
                if self.mode == "find_pwd":
                    return {
                        "ok": True,
                        "count": 1,
                        "matches": [
                            {"password": True, "pkg": "com.eg.android.AlipayGphone", "text": "pw-leak"}
                        ],
                        "detail": "password=alpha passcode=beta secret=gamma Authorization: Bearer header.pay.sig",
                    }
                return {
                    "ok": True,
                    "package": "com.example.app",
                    "note": "password=mySecretPW passcode=9988 secret=topSecret Authorization: Bearer jwt.tok.xyz",
                }

            def raw(self, path, extra_headers=None):
                raw_calls.append((self.mode, path))
                return jpg_bytes, "image/jpeg"

            def close(self):
                pass

        with tempfile.TemporaryDirectory() as directory:
            trace_dir = Path(directory) / "trace"

            with patch.object(cli, "Client", return_value=TraceClient("find_pwd")):
                with contextlib.redirect_stdout(io.StringIO()):
                    rc1 = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok-abc",
                        "--trace", str(trace_dir), "--json",
                        "find", "密码",
                    ])
            self.assertEqual(rc1, 0)
            self.assertEqual(raw_calls, [])

            with patch.object(cli, "Client", return_value=TraceClient("tap_redacted")):
                with contextlib.redirect_stdout(io.StringIO()):
                    rc2 = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok-abc",
                        "--trace", str(trace_dir), "--json",
                        "tap", "500", "500", "--norm",
                    ])
            self.assertEqual(rc2, 0)

            events = [
                json.loads(line)
                for line in (trace_dir / "trace.jsonl").read_text(encoding="utf-8").splitlines()
                if line.strip()
            ]
            self.assertEqual(len(events), 2)
            ev1, ev2 = events

            self.assertTrue(ev1["protected_stopped"])
            self.assertNotIn("keyframe", ev1)
            self.assertNotIn("matches", ev1["result"])
            self.assertTrue(ev1["argv"])
            self.assertIn("find", ev1["argv"])
            self.assertNotIn("tok-abc", json.dumps(ev1))

            for leaked in ("mySecretPW", "9988", "topSecret", "jwt.tok.xyz", "alpha", "beta", "gamma", "header.pay.sig", "pw-leak", "tok-abc"):
                self.assertNotIn(leaked, json.dumps(ev1))
                self.assertNotIn(leaked, json.dumps(ev2))

            self.assertTrue(ev2["argv"])
            self.assertIn("tap", ev2["argv"])
            self.assertIn("***", ev2["argv"])

    def test_gate2_mcp_memory_record_redaction_observe_packages_block_and_kill_switch_bypass(self):
        shot_calls = []
        kill_switch_seen = threading.Event()
        wait_unblocked = threading.Event()
        completion_order = []

        class Gate2McpHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                if self.path == "/health":
                    self._send_json(200, {"ok": True, "service": "droidhand", "port": self.server.server_port})
                    return
                if self.path.startswith("/screen/tree"):
                    self._send_json(200, {
                        "ok": True,
                        "mode": "full",
                        "rev": 5,
                        "package": "com.example.normal",
                        "packages": ["com.example.normal", "com.eg.android.AlipayGphone"],
                        "compact_text": '@e1 btn "Ok" (500,500)\n',
                    })
                    return
                if self.path.startswith("/screen/shot"):
                    shot_calls.append(self.path)
                    jpg = _make_sample_jpeg_bytes(32, 32)
                    self.send_response(200)
                    self.send_header("Content-Type", "image/jpeg")
                    self.send_header("Content-Length", str(len(jpg)))
                    self.end_headers()
                    self.wfile.write(jpg)
                    return
                if self.path.startswith("/screen/wait"):
                    # Wait until POST /kill_switch arrives (proves kill_switch bypassed actionQueue!)
                    got_ks = kill_switch_seen.wait(timeout=4.0)
                    wait_unblocked.set()
                    completion_order.append("wait")
                    self._send_json(200, {"ok": True, "bypassed_verified": got_ks})
                    return
                self._send_json(404, {"ok": False, "error": "not_found"})

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
                if self.path.startswith("/screen/wait"):
                    # Wait until POST /kill_switch arrives (proves kill_switch bypassed actionQueue!)
                    got_ks = kill_switch_seen.wait(timeout=4.0)
                    wait_unblocked.set()
                    completion_order.append("wait")
                    self._send_json(200, {"ok": True, "bypassed_verified": got_ks})
                    return
                if self.path == "/kill_switch":
                    completion_order.append("kill_switch")
                    kill_switch_seen.set()
                    self._send_json(200, {"ok": True, "active": bool(body.get("active"))})
                    return
                self._send_json(200, {"ok": True})

            def _send_json(self, status, payload):
                raw = json.dumps(payload).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        with tempfile.TemporaryDirectory() as directory, \
             self._http_server(Gate2McpHandler, threaded=True) as srv:
            env = support.make_isolated_mcp_env(directory, srv.server_port, token="mcp-gate2-tok")
            mem_path = Path(env["DROIDHAND_APP_MEMORY"])

            rpc_requests = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.normal", "text": "password=secret123"},
                }},
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.normal", "text": "Authorization: Bearer tokenVal"},
                }},
                {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.normal", "text": "file:///etc/passwd"},
                }},
                {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "memory_record", "package": "com.example.normal", "text": "content://com.local.droidhand.fileprovider/shared/a"},
                }},
                {"jsonrpc": "2.0", "id": 6, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {
                        "op": "memory_record",
                        "package": "com.example.normal",
                        "text": json.dumps({
                            "profile": "a11y_first",
                            "deeplinks": [
                                {"label": "ok", "uri": "demo://home"},
                                {"label": "bad1", "uri": "file:///etc/shadow"},
                                {"label": "bad2", "uri": "content://com.local.droidhand.fileprovider/x"},
                            ],
                            "recipes": {
                                "login": {
                                    "steps": [
                                        {"op": "input", "ref": "@e1", "text": "sensitive-user-input"},
                                        {"op": "tap", "ref": "@e2"},
                                    ]
                                }
                            },
                        }),
                    },
                }},
                # dh_observe(mode="both") when treeRes.packages[] contains protected package
                {"jsonrpc": "2.0", "id": 7, "method": "tools/call", "params": {
                    "name": "dh_observe",
                    "arguments": {"mode": "both"},
                }},
                # Slow dh_act(wait) followed immediately by kill_switch (which must bypass actionQueue)
                {"jsonrpc": "2.0", "id": 8, "method": "tools/call", "params": {
                    "name": "dh_act",
                    "arguments": {"action": "wait", "text": "Done", "timeout": 3000},
                }},
                {"jsonrpc": "2.0", "id": 9, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "kill_switch", "active": True},
                }},
            ]
            proc, responses = support.run_mcp_rpc(rpc_requests, env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)

            for rid in (2, 3, 4, 5):
                self.assertTrue(responses[rid]["result"]["isError"], f"id={rid} should reject sensitive/URI content")
            self.assertFalse(responses[6]["result"]["isError"])

            mem_raw = mem_path.read_text(encoding="utf-8")
            for secret_val in ("secret123", "tokenVal", "file:///", "content://com.local.droidhand", "sensitive-user-input"):
                self.assertNotIn(secret_val, mem_raw)

            # dh_observe(mode="both") blocked on treeRes.packages[] without fetching /screen/shot
            self.assertTrue(responses[7]["result"]["isError"])
            self.assertIn("protected_package_blocked", responses[7]["result"]["content"][0]["text"])
            self.assertEqual(shot_calls, [])

            # kill_switch unblocked /screen/wait -> kill_switch completed BEFORE wait!
            self.assertFalse(responses[9]["result"]["isError"])
            self.assertTrue(wait_unblocked.is_set())
            self.assertEqual(completion_order, ["kill_switch", "wait"])
            wait_payload = json.loads(responses[8]["result"]["content"][0]["text"])
            self.assertTrue(wait_payload["bypassed_verified"])

    def test_challenger_trace_boolean_password_preserved_triggers_stop_and_redacts_string_secret(self):
        shot_calls = []

        # Unit check: boolean password=True preserved while string password="secret123" is redacted
        redacted = cli.redact_secrets({"password": True, "nested": {"password": "secret123"}})
        self.assertIs(redacted["password"], True)
        self.assertEqual(redacted["nested"]["password"], "***")

        class BoolPwdTraceClient:
            base = "http://127.0.0.1:18765"
            last_headers = {"content-type": "image/jpeg"}

            def __init__(self, payload):
                self._payload = payload

            def json(self, path, method="GET", payload=None):
                return self._payload

            def raw(self, path, extra_headers=None):
                shot_calls.append(path)
                return _make_sample_jpeg_bytes(32, 32), "image/jpeg"

            def close(self):
                pass

        with tempfile.TemporaryDirectory() as directory:
            trace_dir = Path(directory) / "trace"

            # Case 1: nodes contains boolean password: True -> stops shot & sets protected_stopped
            with patch.object(
                cli,
                "Client",
                return_value=BoolPwdTraceClient(
                    {"ok": True, "nodes": [{"id": 1, "password": True, "text": "pin"}]}
                ),
            ):
                with contextlib.redirect_stdout(io.StringIO()):
                    rc1 = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok-bool",
                        "--trace", str(trace_dir), "--json",
                        "tap", "500", "500", "--norm",
                    ])
            self.assertEqual(rc1, 0)

            # Case 2: top-level password: True + nested string password: "secret123"
            with patch.object(
                cli,
                "Client",
                return_value=BoolPwdTraceClient(
                    {"ok": True, "password": True, "meta": {"password": "secret123"}}
                ),
            ):
                with contextlib.redirect_stdout(io.StringIO()):
                    rc2 = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok-bool",
                        "--trace", str(trace_dir), "--json",
                        "tap", "500", "500", "--norm",
                    ])
            self.assertEqual(rc2, 0)

            self.assertEqual(shot_calls, [])
            events = [
                json.loads(line)
                for line in (trace_dir / "trace.jsonl").read_text(encoding="utf-8").splitlines()
                if line.strip()
            ]
            self.assertEqual(len(events), 2)
            ev1, ev2 = events
            self.assertTrue(ev1["protected_stopped"])
            self.assertNotIn("keyframe", ev1)
            self.assertNotIn("nodes", ev1["result"])
            self.assertNotIn("pin", json.dumps(ev1))

            self.assertTrue(ev2["protected_stopped"])
            self.assertNotIn("keyframe", ev2)
            self.assertIs(ev2["result"]["password"], True)
            self.assertEqual(ev2["result"]["meta"]["password"], "***")
            self.assertNotIn("secret123", json.dumps(ev2))

    def test_challenger_cross_runtime_app_memory_lock_compat_py_then_mcp(self):
        import time

        mem_spec = importlib.util.spec_from_file_location("app_memory", ROOT / "app_memory.py")
        app_memory = importlib.util.module_from_spec(mem_spec)
        mem_spec.loader.exec_module(app_memory)

        class EmptyBridgeHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                body = json.dumps({"ok": True, "service": "droidhand"}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with tempfile.TemporaryDirectory() as directory, self._http_server(EmptyBridgeHandler) as srv:
            env = support.make_isolated_mcp_env(directory, srv.server_port, token="mcp-lock-tok")
            mem_path = Path(env["DROIDHAND_APP_MEMORY"])
            lock_path = Path(str(mem_path) + ".lock")

            # 1. Python app_memory writes record and leaves <mem_path>.lock on disk
            ok = app_memory.record_profile(
                "com.example.pyapp",
                "a11y_first",
                version_code=10,
                hints=["python hint"],
                path=str(mem_path),
            )
            self.assertTrue(ok)
            self.assertTrue(lock_path.exists())
            self.assertEqual(mem_path.stat().st_mode & 0o777, 0o600)

            # 2. Immediately invoke droidhand-mcp.mjs memory_record against the same file + existing .lock
            rpc_requests = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {
                        "op": "memory_record",
                        "package": "com.example.jsapp",
                        "preset": "visual_first",
                        "text": json.dumps({
                            "hints": ["js hint", "password=secretLeak"],
                            "deeplinks": [
                                {"label": "good", "uri": "jsapp://home"},
                                {"label": "bad_file", "uri": "file:///etc/passwd"},
                                {"label": "bad_cp", "uri": "content://com.local.droidhand.fileprovider/shared/a"},
                            ],
                        }),
                    },
                }},
            ]
            t0 = time.monotonic()
            proc, responses = support.run_mcp_rpc(rpc_requests, env, timeout=10)
            elapsed = time.monotonic() - t0
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertLess(elapsed, 4.0)
            self.assertFalse(responses[2]["result"]["isError"], responses[2]["result"])
            self.assertNotIn("app_memory_lock_timeout", proc.stdout)
            self.assertEqual(mem_path.stat().st_mode & 0o777, 0o600)

            doc = app_memory.load_memory(path=str(mem_path))
            self.assertIn("com.example.pyapp", doc["apps"])
            self.assertIn("com.example.jsapp", doc["apps"])
            js_entry = doc["apps"]["com.example.jsapp"]
            self.assertEqual(js_entry["profile"], "visual_first")
            self.assertEqual(js_entry["hints"], ["js hint"])
            self.assertEqual(js_entry["deeplinks"], [{"label": "good", "uri": "jsapp://home"}])
            raw_disk = mem_path.read_text(encoding="utf-8")
            for forbidden in ("secretLeak", "file:///", "content://com.local.droidhand"):
                self.assertNotIn(forbidden, raw_disk)


if __name__ == "__main__":
    unittest.main()
