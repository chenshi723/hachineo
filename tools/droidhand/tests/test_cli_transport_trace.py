# SPDX-License-Identifier: Apache-2.0
"""Unit tests for droidhand_lib.client, droidhand_lib.images, and droidhand_lib.trace (R-141)."""

from __future__ import annotations

import ast
import contextlib
import io
import json
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import types
import unittest
from unittest.mock import patch

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from droidhand_lib import client as dh_client  # noqa: E402
from droidhand_lib import images as dh_images  # noqa: E402
from droidhand_lib import trace as dh_trace  # noqa: E402


def _make_synthetic_png_header(width: int, height: int) -> bytes:
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + struct.pack(">I", len(ihdr)) + b"IHDR" + ihdr + b"\x00\x00\x00\x00"


def _make_synthetic_jpeg_header(width: int, height: int) -> bytes:
    app0 = b"\xff\xe0" + struct.pack(">H", 16) + b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
    sof0_payload = struct.pack(">BHHB", 8, height, width, 3) + b"\x01\x11\x00\x02\x11\x00\x03\x11\x00"
    sof0 = b"\xff\xc0" + struct.pack(">H", len(sof0_payload) + 2) + sof0_payload
    return b"\xff\xd8" + app0 + sof0 + b"\xff\xda\x00\x02\xff\xd9"


def _make_valid_png_1x1() -> bytes:
    return (
        b"\x89PNG\r\n\x1a\n"
        b"\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01\x08\x02\x00\x00\x00\x90wS\xde"
        b"\x00\x00\x00\x0cIDATx\x9cc\xf8\xcf\xc0\x00\x00\x03\x01\x01\x00\x18\xdd\x8d\xb0"
        b"\x00\x00\x00\x00IEND\xaeB`\x82"
    )


@contextlib.contextmanager
def _raw_tcp_bridge(responder):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(8)
    srv.settimeout(0.2)
    stop = threading.Event()
    recorded: list[tuple[str, str]] = []
    lock = threading.Lock()
    workers: list[threading.Thread] = []

    def serve(conn: socket.socket):
        conn.settimeout(2.0)
        with contextlib.suppress(OSError), conn:
            buf = b""
            while b"\r\n\r\n" not in buf:
                chunk = conn.recv(4096)
                if not chunk:
                    return
                buf += chunk
            head = buf.split(b"\r\n\r\n", 1)[0].decode("iso-8859-1")
            parts = head.splitlines()[0].split(" ")
            method, path = parts[0], parts[1]
            with lock:
                recorded.append((method, path))
                idx = len(recorded)
            action, body = responder(method, path, idx)
            if action == "eof":
                return
            raw = json.dumps(body).encode("utf-8")
            conn.sendall(
                f"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {len(raw)}\r\nConnection: close\r\n\r\n".encode("iso-8859-1")
                + raw
            )

    def accept_loop():
        while not stop.is_set():
            try:
                conn, _ = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            t = threading.Thread(target=serve, args=(conn,), daemon=True)
            t.start()
            workers.append(t)

    acc = threading.Thread(target=accept_loop, daemon=True)
    acc.start()
    try:
        yield srv.getsockname()[1], recorded
    finally:
        stop.set()
        srv.close()
        acc.join(timeout=2.0)
        for t in workers:
            t.join(timeout=1.0)


class CliTransportTraceTests(unittest.TestCase):
    def test_module_dependency_direction_no_reverse_imports(self):
        def imported_names(py_path: Path) -> set[str]:
            tree = ast.parse(py_path.read_text(encoding="utf-8"), filename=str(py_path))
            names: set[str] = set()
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    for alias in node.names:
                        names.add(alias.name.split(".")[0])
                elif isinstance(node, ast.ImportFrom):
                    if node.module:
                        names.add(node.module.split(".")[0])
                    for alias in node.names:
                        names.add(alias.name)
            return names

        lib_dir = ROOT / "droidhand_lib"
        for mod in ("client.py", "images.py", "trace.py"):
            imports = imported_names(lib_dir / mod)
            self.assertNotIn("droidhand", imports, f"{mod} must not reverse-import droidhand")
        img_imports = imported_names(lib_dir / "images.py")
        self.assertNotIn("trace", img_imports, "images.py must not depend on trace.py")

    def test_redaction_and_trace_argv_sanitization(self):
        raw = {
            "token": "tok-plain",
            "password": True,
            "nested": {"password": "pw-secret", "confirm_token": "ct-123"},
            "msg": "Authorization: Bearer jwt.body.sig X-DroidHand-Token: hdr1 secret=s2",
            "base64": "QUFBQQ==",
            "observation": {"image": {"base64": "QkJCQg=="}},
        }
        cleaned, sensitive = dh_trace.sanitize_trace_result(raw)
        self.assertTrue(sensitive)
        self.assertTrue(cleaned["protected_stopped"])
        self.assertTrue(cleaned["redacted"])
        self.assertEqual(cleaned["token"], "***")
        self.assertIs(cleaned["password"], True)
        self.assertEqual(cleaned["nested"]["password"], "***")
        self.assertEqual(cleaned["nested"]["confirm_token"], "***")
        self.assertEqual(cleaned["base64"], "<omitted>")
        self.assertEqual(cleaned["observation"], {"mode": "blocked", "error": "protected_package_blocked"})
        dumped = json.dumps(cleaned)
        for leak in ("tok-plain", "pw-secret", "ct-123", "jwt.body.sig", "hdr1", "s2", "QUFBQQ==", "QkJCQg=="):
            self.assertNotIn(leak, dumped)

        argv = [
            "--url", "http://127.0.0.1:18765",
            "--token", "cli-secret-tok",
            "--confirm-token=ct-999",
            "input", "my-bank-pin", "--x", "500", "--y", "600",
        ]
        safe_argv = dh_trace.redact_trace_argv(argv, "input", sensitive=True, args=types.SimpleNamespace(text="my-bank-pin"))
        self.assertNotIn("cli-secret-tok", safe_argv)
        self.assertNotIn("ct-999", " ".join(safe_argv))
        self.assertNotIn("my-bank-pin", safe_argv)
        self.assertIn("--confirm-token=***", safe_argv)
        self.assertIn("input", safe_argv)

    def test_trace_jsonl_malformed_lines_skip_and_strict_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            trace_dir = Path(tmp) / "trace"
            trace_dir.mkdir()
            jsonl = trace_dir / "trace.jsonl"
            jsonl.write_text(
                "\n".join([
                    json.dumps({"step": 1, "command": "tap", "rc": 0, "argv": ["tap", "1", "2"], "result": {"ok": True}}),
                    "",
                    "{broken json line",
                    json.dumps(["not", "an", "object"]),
                    json.dumps({"step": 2, "command": "current", "rc": 0, "argv": ["current"], "result": {"text": "<b>hi</b>"}}),
                ]) + "\n",
                encoding="utf-8",
            )

            events, bad_lines = dh_trace.load_trace_events(str(trace_dir), strict=False)
            self.assertEqual([ev["step"] for ev in events], [1, 2])
            self.assertEqual([b["line"] for b in bad_lines], [3, 4])
            self.assertEqual(bad_lines[1]["error"], "not_json_object")

            html_path = Path(dh_trace.generate_replay_html(str(trace_dir)))
            self.assertTrue(html_path.is_file())
            html_text = html_path.read_text(encoding="utf-8")
            self.assertIn("#1 tap", html_text)
            self.assertIn("#2 current", html_text)
            self.assertIn("&lt;b&gt;hi&lt;/b&gt;", html_text)

            with self.assertRaises(dh_client.CliError) as ctx:
                dh_trace.load_trace_events(str(trace_dir), strict=True)
            self.assertEqual(ctx.exception.error, "invalid_trace_jsonl")
            self.assertEqual(ctx.exception.code, 2)
            self.assertEqual(ctx.exception.extra.get("line"), 3)

            # Non-object JSON line also raises in strict mode
            jsonl.write_text('{"step":1}\n[1,2,3]\n', encoding="utf-8")
            with self.assertRaises(dh_client.CliError) as ctx2:
                dh_trace.load_trace_events(str(trace_dir), strict=True)
            self.assertEqual(ctx2.exception.extra.get("line"), 2)

    def test_optional_pillow_missing_degradation_and_synthetic_images(self):
        png_hdr = _make_synthetic_png_header(640, 1280)
        jpg_hdr = _make_synthetic_jpeg_header(720, 1560)
        png_1x1 = _make_valid_png_1x1()

        no_pil = {"PIL": None, "PIL.Image": None, "PIL.ImageDraw": None, "PIL.ImageFont": None}
        with patch.dict(sys.modules, no_pil):
            self.assertFalse(dh_images.has_pillow())
            self.assertEqual(dh_images.image_dimensions(png_hdr), (640, 1280))
            self.assertEqual(dh_images.image_dimensions(jpg_hdr), (720, 1560))
            self.assertIsNone(dh_images.image_dimensions(b"not-an-image"))
            self.assertIsNone(dh_images.apply_grid(png_1x1, "png", 80))
            same = dh_images.annotate_action_frame(
                png_1x1, "tap", types.SimpleNamespace(xy=[500, 500], norm=True), [1080, 2340]
            )
            self.assertEqual(same, png_1x1)

        # Atomic shot writing and unique path under explicit tmp_dir
        with tempfile.TemporaryDirectory() as tmp:
            p1 = dh_images.next_shot_path(tmp, "png")
            p2 = dh_images.next_shot_path(tmp, "png")
            self.assertNotEqual(p1, p2)
            self.assertEqual(Path(p1).parent, Path(tmp))
            dh_images.write_shot_atomic(p1, png_1x1)
            self.assertEqual(Path(p1).read_bytes(), png_1x1)
            self.assertEqual([f for f in Path(tmp).iterdir() if f.name.startswith(".shot.")], [])

        # When Pillow is available, verify synthetic grid + trajectory annotation produce valid images
        if dh_images.has_pillow():
            from PIL import Image
            buf = io.BytesIO()
            Image.new("RGB", (120, 200), (24, 32, 48)).save(buf, "PNG")
            src_png = buf.getvalue()

            gridded_jpg = dh_images.apply_grid(src_png, "jpg", 70)
            self.assertIsNotNone(gridded_jpg)
            self.assertEqual(dh_images.image_dimensions(gridded_jpg), (120, 200))

            for cmd, ns in (
                ("tap", types.SimpleNamespace(xy=[500, 500], norm=True)),
                ("input", types.SimpleNamespace(x=60, y=100, norm=False)),
                ("swipe", types.SimpleNamespace(x1=100, y1=800, x2=100, y2=200, norm=True)),
                ("pinch", types.SimpleNamespace(cx=500, cy=500, norm=True)),
            ):
                annotated = dh_images.annotate_action_frame(src_png, cmd, ns, [120, 200])
                self.assertEqual(dh_images.image_dimensions(annotated), (120, 200))

    def test_client_retry_budget_and_injected_trace_client(self):
        # 1. Read-only GET retries once on disconnect (total 2); POST write never retries (total 1)
        def eof_once_then_ok(method, path, idx):
            if idx == 1:
                return ("eof", None)
            return ("ok", {"ok": True, "attempt": idx})

        with _raw_tcp_bridge(eof_once_then_ok) as (port, rec):
            c = dh_client.Client(f"http://127.0.0.1:{port}", "tok", timeout=2.0)
            try:
                res = c.json("/screen/current")
            finally:
                c.close()
        self.assertTrue(res["ok"])
        self.assertEqual(len(rec), 2)

        with _raw_tcp_bridge(lambda m, p, i: ("eof", None)) as (port, rec):
            c = dh_client.Client(f"http://127.0.0.1:{port}", "tok", timeout=2.0)
            try:
                c._allow_retry = False
                with self.assertRaises(dh_client.BridgeTransportError) as ctx:
                    c.json("/screen/current")
                self.assertFalse(ctx.exception.outcome_unknown)
                self.assertFalse(ctx.exception.retried)
            finally:
                c.close()
        self.assertEqual(len(rec), 1)

        with _raw_tcp_bridge(lambda m, p, i: ("eof", None)) as (port, rec):
            c = dh_client.Client(f"http://127.0.0.1:{port}", "tok", timeout=2.0)
            try:
                with self.assertRaises(dh_client.BridgeTransportError) as ctx:
                    c.json("/screen/tap", "POST", {"x": 10, "y": 20})
                self.assertTrue(ctx.exception.outcome_unknown)
                self.assertTrue(c.transmitted_write)
            finally:
                c.close()
        self.assertEqual(len(rec), 1)

        # 2. TraceRecorder uses injected client & cmd_replay handles missing ffmpeg / missing keyframes
        png_1x1 = _make_valid_png_1x1()
        raw_calls = []

        class InjectedClient:
            last_headers = {"x-droidhand-screen-width": "100", "x-droidhand-screen-height": "200"}

            def raw(self, path, extra_headers=None):
                raw_calls.append(path)
                return png_1x1, "image/png"

        with tempfile.TemporaryDirectory() as tmp:
            trace_dir = Path(tmp) / "t"
            rec_obj = dh_trace.TraceRecorder(str(trace_dir), annotate_fn=lambda b, *a: b)
            args = types.SimpleNamespace(
                display=0, command="tap", xy=[50, 100], norm=False,
                _last_result={"ok": True, "package": "com.example.ok"},
            )
            rec_obj.record_step(InjectedClient(), args, 0, ["--token", "sec", "tap", "50", "100"])
            self.assertEqual(len(raw_calls), 1)
            self.assertTrue((trace_dir / "frames" / "step-0001.jpg").is_file())

            # Missing ffmpeg returns exit 1 and still keeps replay.html
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = dh_trace.cmd_replay(
                    None,
                    types.SimpleNamespace(trace_dir=str(trace_dir), video=True, out="", json=True),
                    which_fn=lambda _: None,
                )
            self.assertEqual(rc, 1)
            payload = json.loads(out.getvalue())
            self.assertEqual(payload["error"], "ffmpeg_not_available")
            self.assertTrue(Path(payload["replay_html"]).is_file())

            # Empty frames directory returns no_keyframes
            empty_dir = Path(tmp) / "empty_trace"
            empty_dir.mkdir()
            out2 = io.StringIO()
            with contextlib.redirect_stdout(out2):
                rc2 = dh_trace.cmd_replay(
                    None,
                    types.SimpleNamespace(trace_dir=str(empty_dir), video=True, out="", json=True),
                    which_fn=lambda _: "/usr/bin/ffmpeg",
                )
            self.assertEqual(rc2, 1)
            self.assertEqual(json.loads(out2.getvalue())["error"], "no_keyframes")

    def test_entrypoint_works_from_arbitrary_cwd_without_pillow(self):
        with _raw_tcp_bridge(lambda m, p, i: ("ok", {"ok": True, "service": "droidhand", "screen": [720, 1560]})) as (port, _):
            with tempfile.TemporaryDirectory() as other_cwd:
                # Run droidhand.py from an unrelated cwd with PIL blocked via sitecustomize-free -c wrapper
                runner = (
                    "import runpy, sys; "
                    "sys.modules['PIL'] = None; "
                    f"sys.argv = [{str(ROOT / 'droidhand.py')!r}, '--url', 'http://127.0.0.1:{port}', '--json', 'health']; "
                    f"runpy.run_path({str(ROOT / 'droidhand.py')!r}, run_name='__main__')"
                )
                proc = subprocess.run(
                    [sys.executable, "-B", "-c", runner],
                    cwd=other_cwd,
                    capture_output=True,
                    text=True,
                    timeout=10,
                    check=False,
                )
                self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
                parsed = json.loads(proc.stdout)
                self.assertTrue(parsed["ok"])
                self.assertEqual(parsed["screen"], [720, 1560])


if __name__ == "__main__":
    unittest.main()
