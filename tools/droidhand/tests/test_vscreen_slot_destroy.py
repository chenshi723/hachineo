# SPDX-License-Identifier: Apache-2.0
import contextlib
from http.server import BaseHTTPRequestHandler
import json
import shutil
import tempfile
import unittest

try:
    import support
except ImportError:
    from tests import support


class VscreenSlotDestroyBlastRadiusTests(unittest.TestCase):
    @contextlib.contextmanager
    def _synthetic_bridge(self, mode_ref):
        calls = []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _send(self, code, obj):
                raw = json.dumps(obj).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                raw_body = self.rfile.read(length) if length else b""
                try:
                    body = json.loads(raw_body.decode("utf-8")) if raw_body else None
                except Exception:
                    body = raw_body.decode("utf-8", errors="replace")
                calls.append(("POST", self.path, body))

                if self.path == "/vscreen/slot/destroy":
                    mode = mode_ref["mode"]
                    if mode == "ok":
                        self._send(200, {
                            "ok": True,
                            "destroyed": True,
                            "display_id": body.get("display") if isinstance(body, dict) else None,
                        })
                    elif mode == "display_not_found":
                        self._send(404, {
                            "ok": False,
                            "error": "display_not_found",
                            "display_id": body.get("display") if isinstance(body, dict) else None,
                        })
                    elif mode == "legacy_not_found":
                        self._send(404, {
                            "ok": False,
                            "error": "not_found",
                        })
                    elif mode == "error_500":
                        self._send(500, {
                            "ok": False,
                            "error": "internal_error",
                            "detail": "vscreen_core_busy",
                        })
                    elif mode == "timeout_504":
                        self._send(504, {
                            "ok": False,
                            "error": "request_timeout",
                            "detail": "slot_destroy_timed_out",
                        })
                    elif mode == "drop_connection":
                        self.close_connection = True
                        return
                    else:
                        self._send(500, {"ok": False, "error": f"unexpected_mode_{mode}"})
                    return

                if self.path == "/vscreen/destroy":
                    self._send(200, {"ok": True, "destroyed_all": True})
                    return

                self._send(404, {"ok": False, "error": "not_found"})

        with support.loopback_http_server(Handler, threaded=True) as server:
            yield server, calls

    def _call_vscreen_destroy(self, server_port, arguments):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        with tempfile.TemporaryDirectory() as directory:
            env = support.make_isolated_mcp_env(directory, server_port, token="test-slot-destroy-token")
            requests = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "vscreen_destroy", **arguments},
                }},
            ]
            proc, responses = support.run_mcp_rpc(requests, env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            result = responses[2]["result"]
            payload = json.loads(result["content"][0]["text"])
            return result, payload

    @staticmethod
    def _count_paths(calls):
        slot_count = sum(1 for m, p, _ in calls if m == "POST" and p == "/vscreen/slot/destroy")
        core_count = sum(1 for m, p, _ in calls if m == "POST" and p == "/vscreen/destroy")
        return slot_count, core_count

    def test_1_slot_destroy_success_calls_only_slot_endpoint(self):
        mode = {"mode": "ok"}
        with self._synthetic_bridge(mode) as (srv, calls):
            result, payload = self._call_vscreen_destroy(srv.server_port, {"display": 12})

        slot_count, core_count = self._count_paths(calls)
        self.assertEqual(slot_count, 1, calls)
        self.assertEqual(core_count, 0, calls)
        self.assertEqual(calls[0][2], {"display": 12})
        self.assertFalse(result["isError"], result)
        self.assertTrue(payload["ok"])
        self.assertTrue(payload["destroyed"])
        self.assertEqual(payload["display_id"], 12)

    def test_2_slot_missing_404_display_not_found_never_destroys_core(self):
        mode = {"mode": "display_not_found"}
        with self._synthetic_bridge(mode) as (srv, calls):
            result, payload = self._call_vscreen_destroy(srv.server_port, {"display": 99})

        slot_count, core_count = self._count_paths(calls)
        self.assertEqual(slot_count, 1, calls)
        self.assertEqual(core_count, 0, f"Must NEVER escalate to /vscreen/destroy: {calls}")
        self.assertTrue(result["isError"], result)
        self.assertFalse(payload["ok"])
        self.assertEqual(payload["error"], "display_not_found")
        self.assertEqual(payload["http"], 404)
        self.assertEqual(payload["display_id"], 99)

    def test_3_legacy_bridge_404_not_found_never_destroys_core_and_notes_unsupported(self):
        mode = {"mode": "legacy_not_found"}
        with self._synthetic_bridge(mode) as (srv, calls):
            result, payload = self._call_vscreen_destroy(srv.server_port, {"display": 12})

        slot_count, core_count = self._count_paths(calls)
        self.assertEqual(slot_count, 1, calls)
        self.assertEqual(core_count, 0, f"Must NEVER escalate to /vscreen/destroy on legacy bridge: {calls}")
        self.assertTrue(result["isError"], result)
        self.assertFalse(payload["ok"])
        self.assertEqual(payload["error"], "not_found")
        self.assertEqual(payload["http"], 404)
        note_text = str(payload.get("hint") or payload.get("note") or payload.get("message") or "")
        self.assertIn("not supported", note_text.lower(), payload)
        self.assertIn("slot", note_text.lower(), payload)

    def test_4_bridge_errors_and_timeouts_never_destroy_core(self):
        for err_mode, expected_err, expected_http in (
            ("error_500", "internal_error", 500),
            ("timeout_504", "request_timeout", 504),
        ):
            with self.subTest(mode=err_mode):
                mode = {"mode": err_mode}
                with self._synthetic_bridge(mode) as (srv, calls):
                    result, payload = self._call_vscreen_destroy(srv.server_port, {"display": 12})

                slot_count, core_count = self._count_paths(calls)
                self.assertEqual(slot_count, 1, calls)
                self.assertEqual(core_count, 0, calls)
                self.assertTrue(result["isError"], result)
                self.assertFalse(payload["ok"])
                self.assertEqual(payload["error"], expected_err)
                self.assertEqual(payload["http"], expected_http)

        with self.subTest(mode="drop_connection"):
            mode = {"mode": "drop_connection"}
            with self._synthetic_bridge(mode) as (srv, calls):
                result, payload = self._call_vscreen_destroy(srv.server_port, {"display": 12})

            slot_count, core_count = self._count_paths(calls)
            self.assertEqual(slot_count, 1, calls)
            self.assertEqual(core_count, 0, calls)
            self.assertTrue(result["isError"], result)
            self.assertFalse(payload["ok"])
            self.assertEqual(payload["error"], "write_outcome_unknown")
            self.assertEqual(payload["cause"], "bridge_unreachable")
            self.assertIs(payload["recheck_required"], True)
            self.assertEqual(payload["outcome"], "unknown")
            self.assertIs(payload["retried"], False)

    def test_5_explicit_whole_core_destroy_without_positive_display(self):
        for label, extra_args in (("omitted", {}), ("zero", {"display": 0}), ("negative", {"display": -1})):
            with self.subTest(display_arg=label):
                mode = {"mode": "ok"}
                with self._synthetic_bridge(mode) as (srv, calls):
                    result, payload = self._call_vscreen_destroy(srv.server_port, extra_args)

                slot_count, core_count = self._count_paths(calls)
                self.assertEqual(slot_count, 0, calls)
                self.assertEqual(core_count, 1, calls)
                self.assertEqual(calls[0][2], {})
                self.assertFalse(result["isError"], result)
                self.assertTrue(payload["ok"])
                self.assertTrue(payload["destroyed_all"])


if __name__ == "__main__":
    unittest.main()
