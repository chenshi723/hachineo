# SPDX-License-Identifier: Apache-2.0
"""Unit tests for MCP vscreen delegation adapter, single-delegation, and R-24 blast-radius isolation (R-145)."""

from __future__ import annotations

from http.server import BaseHTTPRequestHandler
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import unittest

try:
    import support
except ImportError:
    from tests import support

ROOT = support.ROOT
VSCREEN_MJS = ROOT / "mcp" / "vscreen.mjs"


def _run_node(js_body: str, timeout: float = 15.0) -> dict:
    proc = subprocess.run(
        ["node", "--input-type=module", "-e", js_body],
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )
    if proc.returncode != 0:
        raise AssertionError(f"node failed ({proc.returncode}): {proc.stderr}\n{proc.stdout}")
    return json.loads(proc.stdout.strip().splitlines()[-1])


class McpVscreenDelegationTests(unittest.TestCase):
    def test_cli_path_resolved_from_entry_dir_and_no_cli_lifecycle_duplication(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        src = VSCREEN_MJS.read_text(encoding="utf-8")
        code_only = support.strip_java_comments(src)
        # Never replicate CLI vscreen-state/priv/register lifecycle or reverse-import entrypoint
        for forbidden in ("vscreen-state.json", "/vscreen/register", "/vscreen/slot/create", "app_process", "VsCore"):
            self.assertNotIn(forbidden, code_only, f"mcp/vscreen.mjs code must not contain CLI lifecycle token {forbidden!r}")
        self.assertIsNone(re.search(r"""from\s+['"][^'"]*droidhand-mcp\.mjs['"]""", code_only))

        with tempfile.TemporaryDirectory() as tmp:
            custom_entry = Path(tmp) / "custom_root"
            custom_entry.mkdir()
            probe = _run_node(
                f"import {{ resolveCliPath, buildCreateCliArgs, createVscreenAdapter }} from {str(VSCREEN_MJS)!r};\n"
                f"const defaultResolved = resolveCliPath({{ env: {{}} }});\n"
                f"const entryResolved = resolveCliPath({{ entryDir: {str(custom_entry)!r}, env: {{}} }});\n"
                f"const envOverride = resolveCliPath({{ entryDir: {str(custom_entry)!r}, env: {{ DROIDHAND_CLI: '/tmp/override_cli.py' }} }});\n"
                "let spawnCount = 0;\n"
                "const fakeBridge = {\n"
                "  endpoint: { baseUrl: 'http://127.0.0.1:18765' }, token: 'tok-abc123',\n"
                "  refreshCredentialsIfNeeded() {},\n"
                "  async json() { return { ok: false, error: 'privileged_create_required' }; },\n"
                "};\n"
                f"const missingCliAdapter = createVscreenAdapter({{ bridge: fakeBridge, entryDir: {str(custom_entry)!r}, env: {{}}, spawnFn: () => {{ spawnCount++; throw new Error('must not spawn'); }} }});\n"
                "const missingRes = await missingCliAdapter.create({});\n"
                "const badPreset = buildCreateCliArgs('/fake/droidhand.py', { preset: 'ultra' });\n"
                "const badWidth = buildCreateCliArgs('/fake/droidhand.py', { width: 0 });\n"
                "const badIdle = buildCreateCliArgs('/fake/droidhand.py', { idle_exit: -5 });\n"
                "console.log(JSON.stringify({ defaultResolved, entryResolved, envOverride, missingRes, spawnCount, badPreset, badWidth, badIdle }));\n"
            )

        self.assertEqual(Path(probe["defaultResolved"]).resolve(), (ROOT / "droidhand.py").resolve())
        self.assertEqual(Path(probe["entryResolved"]).resolve(), (custom_entry / "droidhand.py").resolve())
        self.assertEqual(probe["envOverride"], "/tmp/override_cli.py")
        self.assertEqual(probe["spawnCount"], 0)
        self.assertFalse(probe["missingRes"]["ok"])
        self.assertEqual(probe["missingRes"]["error"], "cli_not_found")
        self.assertEqual(probe["badPreset"]["error"], "invalid_preset")
        self.assertEqual(probe["badWidth"]["error"], "invalid_parameter")
        self.assertEqual(probe["badIdle"]["error"], "invalid_parameter")

    def test_reuse_zero_spawns_delegate_once_and_denial_passthrough(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        state = {
            "bridge_status": 200,
            "bridge_resp": {"ok": True, "reused": True, "display_id": 11},
            "kill_switch_status": 200,
            "kill_switch_resp": {"ok": True, "active": False},
        }
        bridge_calls = []

        class VscreenBridgeHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _send(self, code, obj):
                raw = json.dumps(obj).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self):
                bridge_calls.append(("GET", self.path))
                if self.path == "/kill_switch":
                    self._send(state["kill_switch_status"], state["kill_switch_resp"])
                    return
                self._send(404, {"ok": False, "error": "not_found"})

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
                bridge_calls.append(("POST", self.path, body))
                if self.path == "/vscreen/create":
                    self._send(state["bridge_status"], state["bridge_resp"])
                    return
                self._send(404, {"ok": False, "error": "not_found"})

        secret_tok = "vscreen-r145-secret-token-9988"

        with tempfile.TemporaryDirectory() as tmp, support.loopback_http_server(VscreenBridgeHandler, threaded=True) as srv:
            tmp_dir = Path(tmp)
            cli_log = tmp_dir / "cli_calls.jsonl"
            fake_cli = tmp_dir / "fake_droidhand.py"
            fake_cli.write_text(
                f"""import json, os, sys
with open({str(cli_log)!r}, "a", encoding="utf-8") as f:
    f.write(json.dumps({{"argv": sys.argv[1:], "url": os.environ.get("DROIDHAND_URL"), "token": os.environ.get("DROIDHAND_TOKEN")}}) + "\\n")
if "--width" in sys.argv and "888" in sys.argv:
    print(json.dumps({{"ok": False, "error": "priv_denied", "hint": "Shizuku denied"}}))
    sys.exit(1)
if "--width" in sys.argv and "777" in sys.argv:
    sys.stderr.write("crash token=" + os.environ.get("DROIDHAND_TOKEN", "") + "\\n")
    sys.exit(2)
print(json.dumps({{"ok": True, "created": True, "display_id": 21, "token": "must-strip"}}))
""",
                encoding="utf-8",
            )
            env = support.make_isolated_mcp_env(
                tmp, srv.server_port, token=secret_tok, extra_env={"DROIDHAND_CLI": str(fake_cli)},
            )

            def call_create(arguments):
                proc, resps = support.run_mcp_rpc([
                    {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                    {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                        "name": "dh_manage",
                        "arguments": {"op": "vscreen_create", **arguments},
                    }},
                ], env, timeout=15)
                self.assertEqual(proc.returncode, 0, proc.stderr)
                res = resps[2]["result"]
                return res, json.loads(res["content"][0]["text"])

            def count_cli_calls():
                if not cli_log.exists():
                    return 0
                return len([l for l in cli_log.read_text(encoding="utf-8").splitlines() if l.strip()])

            # 1. Reuse existing virtual screen -> 0 CLI spawns
            res_reuse, body_reuse = call_create({"preset": "fast"})
            self.assertFalse(res_reuse["isError"])
            self.assertEqual((body_reuse["reused"], body_reuse["display_id"]), (True, 11))
            self.assertEqual(count_cli_calls(), 0)

            # 2. Bridge denials / errors pass through directly with 0 CLI spawns
            for status_code, resp_obj in (
                (423, {"ok": False, "error": "kill_switch_active"}),
                (401, {"ok": False, "error": "unauthorized"}),
                (409, {"ok": False, "error": "slot_limit_reached"}),
                (500, {"ok": False, "error": "internal_error", "detail": "bridge_down"}),
            ):
                state["bridge_status"] = status_code
                state["bridge_resp"] = resp_obj
                res_err, body_err = call_create({})
                self.assertTrue(res_err["isError"], resp_obj)
                self.assertEqual(body_err["error"], resp_obj["error"])
                self.assertEqual(body_err["http"], status_code)
                self.assertEqual(count_cli_calls(), 0)

            # 3. force=true when GET /kill_switch fails or active -> 0 CLI spawns
            state["kill_switch_status"] = 200
            state["kill_switch_resp"] = {"ok": True, "active": True}
            res_fks, body_fks = call_create({"force": True})
            self.assertTrue(res_fks["isError"])
            self.assertEqual(body_fks["error"], "kill_switch_active")
            self.assertEqual(count_cli_calls(), 0)

            state["kill_switch_status"] = 401
            state["kill_switch_resp"] = {"ok": False, "error": "unauthorized"}
            res_f401, body_f401 = call_create({"force": True})
            self.assertTrue(res_f401["isError"])
            self.assertEqual(body_f401["error"], "unauthorized")
            self.assertEqual(count_cli_calls(), 0)

            # 4. Invalid CLI argument rejected locally before spawning CLI
            state["bridge_status"] = 400
            state["bridge_resp"] = {"ok": False, "error": "privileged_create_required"}
            res_bad, body_bad = call_create({"preset": "invalid_preset"})
            self.assertTrue(res_bad["isError"])
            self.assertEqual(body_bad["error"], "invalid_preset")
            self.assertEqual(count_cli_calls(), 0)

            # 5. privileged_create_required -> delegates EXACTLY ONCE on success
            res_ok, body_ok = call_create({"preset": "fast", "max_slots": 2})
            self.assertFalse(res_ok["isError"])
            self.assertEqual((body_ok["created"], body_ok["display_id"]), (True, 21))
            self.assertNotIn("token", body_ok)
            self.assertEqual(count_cli_calls(), 1)

            # 6. CLI structured error (priv_denied) -> delegated ONCE, never retried, passed through
            res_deny, body_deny = call_create({"width": 888})
            self.assertTrue(res_deny["isError"])
            self.assertEqual(body_deny["error"], "priv_denied")
            self.assertEqual(count_cli_calls(), 2)

            # 7. CLI non-JSON crash -> delegated ONCE, token redacted
            res_crash, body_crash = call_create({"width": 777})
            self.assertTrue(res_crash["isError"])
            self.assertEqual(body_crash["error"], "vscreen_create_failed")
            self.assertEqual(body_crash["exit_code"], 2)
            self.assertNotIn(secret_tok, json.dumps(body_crash))
            self.assertIn("***", body_crash["detail"])
            self.assertEqual(count_cli_calls(), 3)

    def test_single_slot_destroy_never_escalates_and_kill_switch_bypasses_create(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        # 1. Single-slot failure regression (R-24 / S6-01): 404 display_not_found & legacy not_found never hit /vscreen/destroy
        destroy_calls = []
        destroy_mode = {"mode": "display_not_found"}

        class SlotAndKillBridge(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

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
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
                destroy_calls.append((self.path, body))
                if self.path == "/vscreen/slot/destroy":
                    if destroy_mode["mode"] == "display_not_found":
                        self._send(404, {"ok": False, "error": "display_not_found", "display_id": body.get("display")})
                    else:
                        self._send(404, {"ok": False, "error": "not_found"})
                    return
                if self.path == "/vscreen/destroy":
                    self._send(200, {"ok": True, "destroyed_all": True})
                    return
                if self.path == "/vscreen/create":
                    self._send(400, {"ok": False, "error": "privileged_create_required"})
                    return
                if self.path == "/kill_switch":
                    kill_event.set()
                    if release_file["path"] is not None:
                        release_file["path"].write_text("go", encoding="utf-8")
                    self._send(200, {"ok": True, "active": bool(body.get("active"))})
                    return
                self._send(404, {"ok": False, "error": "not_found"})

        kill_event = threading.Event()
        release_file = {"path": None}

        with tempfile.TemporaryDirectory() as tmp, \
             support.loopback_http_server(SlotAndKillBridge, threaded=True, keep_alive=True) as srv:
            tmp_dir = Path(tmp)
            gate = tmp_dir / "release.flag"
            release_file["path"] = gate
            blocking_cli = tmp_dir / "blocking_cli.py"
            blocking_cli.write_text(
                f"""import json, pathlib, time
gate = pathlib.Path({str(gate)!r})
deadline = time.monotonic() + 5.0
while not gate.exists() and time.monotonic() < deadline:
    time.sleep(0.02)
print(json.dumps({{"ok": True, "created": True, "unblocked_by_ks": gate.exists()}}))
""",
                encoding="utf-8",
            )
            env = support.make_isolated_mcp_env(
                tmp, srv.server_port, token="r145-slot-tok", extra_env={"DROIDHAND_CLI": str(blocking_cli)},
            )

            # Single-slot 404 cases
            for mode_name in ("display_not_found", "not_found"):
                destroy_calls.clear()
                destroy_mode["mode"] = mode_name
                proc, resps = support.run_mcp_rpc([
                    {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
                        "name": "dh_manage", "arguments": {"op": "vscreen_destroy", "display": 12},
                    }},
                ], env, timeout=15)
                self.assertEqual(proc.returncode, 0, proc.stderr)
                payload = json.loads(resps[1]["result"]["content"][0]["text"])
                self.assertTrue(resps[1]["result"]["isError"])
                self.assertEqual(payload["error"], mode_name)
                self.assertEqual([p for p, _ in destroy_calls], ["/vscreen/slot/destroy"])

            # Kill-switch bypasses blocked vscreen_create CLI delegation
            destroy_calls.clear()
            kill_event.clear()
            proc, resps = support.run_mcp_rpc([
                {"jsonrpc": "2.0", "id": 20, "method": "tools/call", "params": {
                    "name": "dh_manage", "arguments": {"op": "vscreen_create", "preset": "fast"},
                }},
                {"jsonrpc": "2.0", "id": 21, "method": "tools/call", "params": {
                    "name": "dh_manage", "arguments": {"op": "kill_switch", "active": True},
                }},
            ], env, timeout=15)
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertTrue(kill_event.is_set())
            create_payload = json.loads(resps[20]["result"]["content"][0]["text"])
            ks_payload = json.loads(resps[21]["result"]["content"][0]["text"])
            self.assertTrue(create_payload["unblocked_by_ks"])
            self.assertTrue(ks_payload["active"])


if __name__ == "__main__":
    unittest.main()
