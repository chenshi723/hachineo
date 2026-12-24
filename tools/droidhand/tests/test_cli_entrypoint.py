# SPDX-License-Identifier: Apache-2.0
"""Unit tests for thin CLI entrypoint, argparse help/exit codes, session reuse, and passthrough (R-143)."""

from __future__ import annotations

import ast
import contextlib
from http.server import BaseHTTPRequestHandler
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
SCRIPT = ROOT / "droidhand.py"

SPEC = importlib.util.spec_from_file_location("droidhand_entry_test", SCRIPT)
cli = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cli)

EXPECTED_SUBCOMMANDS = {
    "health", "apps", "launch", "open", "shortcuts", "share", "tree", "find",
    "wait", "scroll-find", "tap", "longpress", "input", "swipe", "pinch", "drag",
    "key", "shot", "current", "batch", "notifications", "kill-switch", "session",
    "replay", "vscreen", "selftest",
}


class CliEntrypointTests(unittest.TestCase):
    def test_thin_entrypoint_and_no_reverse_imports_in_package(self):
        entry_lines = len(SCRIPT.read_text(encoding="utf-8").splitlines())
        self.assertLessEqual(entry_lines, 420, f"droidhand.py should remain a thin entrypoint, got {entry_lines}")

        lib_dir = ROOT / "droidhand_lib"
        py_files = sorted(lib_dir.glob("*.py"))
        self.assertGreaterEqual(len(py_files), 9)
        for py_path in py_files:
            tree = ast.parse(py_path.read_text(encoding="utf-8"), filename=py_path.name)
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    for alias in node.names:
                        self.assertNotEqual(alias.name.split(".")[0], "droidhand", py_path.name)
                elif isinstance(node, ast.ImportFrom) and node.module:
                    self.assertNotEqual(node.module.split(".")[0], "droidhand", py_path.name)

    def test_help_output_subcommand_inventory_and_exit_codes(self):
        parser = cli.build_parser()
        sub_actions = [a for a in parser._actions if getattr(a, "choices", None) and a.dest == "command"]
        self.assertEqual(len(sub_actions), 1)
        self.assertEqual(set(sub_actions[0].choices.keys()), EXPECTED_SUBCOMMANDS)

        # --help exits 0 from an unrelated cwd and includes usage + epilog examples
        with tempfile.TemporaryDirectory() as other_cwd:
            proc_help = subprocess.run(
                [sys.executable, "-B", str(SCRIPT), "--help"],
                cwd=other_cwd, capture_output=True, text=True, timeout=10, check=False,
            )
            self.assertEqual(proc_help.returncode, 0, proc_help.stderr)
            self.assertIn("DroidHand 本地控制命令行", proc_help.stdout)
            self.assertIn("vscreen", proc_help.stdout)
            self.assertIn("session", proc_help.stdout)

            # Subcommand --help also exits 0
            proc_vs = subprocess.run(
                [sys.executable, "-B", str(SCRIPT), "vscreen", "--help"],
                cwd=other_cwd, capture_output=True, text=True, timeout=10, check=False,
            )
            self.assertEqual(proc_vs.returncode, 0, proc_vs.stderr)
            for sub_name in ("create", "status", "clear", "destroy", "slots"):
                self.assertIn(sub_name, proc_vs.stdout)

            # Unknown subcommand exits 2
            proc_bad = subprocess.run(
                [sys.executable, "-B", str(SCRIPT), "does-not-exist"],
                cwd=other_cwd, capture_output=True, text=True, timeout=10, check=False,
            )
            self.assertEqual(proc_bad.returncode, 2)

        # --json works both before and after subcommand
        with patch.object(cli, "Client") as mock_client:
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.json.return_value = {"ok": True, "service": "droidhand", "screen": [720, 1560]}
            for argv in (["--url", "http://127.0.0.1:18765", "--json", "health"],
                         ["--url", "http://127.0.0.1:18765", "health", "--json"]):
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    rc = cli.main(argv)
                self.assertEqual(rc, 0)
                self.assertTrue(json.loads(out.getvalue())["ok"])

    def test_session_reuses_single_client_without_closing_and_supports_passthrough(self):
        created_clients = []
        close_calls = []

        class CountingHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            requests_seen = []

            def log_message(self, *args):
                pass

            def _send(self, payload: dict):
                raw = json.dumps(payload).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self):
                self.requests_seen.append(("GET", self.path))
                if self.path == "/health":
                    self._send({"ok": True, "service": "droidhand", "screen": [1080, 2340]})
                elif self.path == "/ime/status":
                    self._send({"ok": True, "ime_enabled": True, "passthrough": "get"})
                elif self.path.startswith("/screen/current"):
                    self._send({"ok": True, "package": "com.example.session", "screen": [1080, 2340]})
                else:
                    self._send({"ok": True, "path": self.path})

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
                self.requests_seen.append(("POST", self.path, body))
                self._send({"ok": True, "echo_path": self.path, "echo_body": body})

        orig_client = cli.Client

        class TrackedClient(orig_client):
            def __init__(self, *args, **kwargs):
                super().__init__(*args, **kwargs)
                created_clients.append(self)

            def close(self):
                close_calls.append(len(CountingHandler.requests_seen))
                super().close()

        with support.loopback_http_server(CountingHandler, keep_alive=True) as srv:
            ndjson_in = "\n".join([
                "not valid json",
                json.dumps([1, 2, 3]),
                json.dumps({"id": "c1", "argv": ["health"]}),
                json.dumps({"id": "c2", "cmd": "current", "args": []}),
                json.dumps({"id": "p1", "path": "/ime/status"}),
                json.dumps({"id": "p2", "path": "/ime/restore", "method": "POST", "body": {"reason": "test"}}),
                json.dumps({"id": "bad", "argv": ["tap", "NaN", "10"]}),
                json.dumps({"id": "c3", "argv": ["tap", "100", "200"]}),
                json.dumps({"id": "bye", "cmd": "quit"}),
            ]) + "\n"
            out = io.StringIO()
            with patch.object(cli, "Client", TrackedClient), \
                 patch.object(sys, "stdin", io.StringIO(ndjson_in)), \
                 contextlib.redirect_stdout(out):
                rc = cli.main([
                    "--url", f"http://127.0.0.1:{srv.server_port}",
                    "--token", "sess-tok", "session",
                ])

        self.assertEqual(rc, 0)
        # Only one Client instantiated for the entire session, and closed exactly once AFTER all 5 HTTP requests
        self.assertEqual(len(created_clients), 1)
        self.assertEqual(close_calls, [5])

        lines = [json.loads(line) for line in out.getvalue().splitlines() if line.strip()]
        self.assertEqual(len(lines), 9)
        self.assertEqual(lines[0]["error"], "invalid_json")
        self.assertEqual(lines[1]["error"], "invalid_request")
        self.assertEqual((lines[2]["id"], lines[2]["ok"]), ("c1", True))
        self.assertEqual((lines[3]["id"], lines[3]["ok"], lines[3]["result"]["package"]), ("c2", True, "com.example.session"))
        self.assertEqual((lines[4]["id"], lines[4]["ok"], lines[4]["result"]["passthrough"]), ("p1", True, "get"))
        self.assertEqual((lines[5]["id"], lines[5]["ok"], lines[5]["result"]["echo_body"]), ("p2", True, {"reason": "test"}))
        self.assertEqual((lines[6]["id"], lines[6]["ok"], lines[6]["result"]["error"]), ("bad", False, "invalid_arguments"))
        self.assertEqual((lines[7]["id"], lines[7]["ok"], lines[7]["result"]["echo_path"]), ("c3", True, "/screen/tap"))
        self.assertEqual((lines[8]["id"], lines[8]["closed"]), ("bye", True))


if __name__ == "__main__":
    unittest.main()
